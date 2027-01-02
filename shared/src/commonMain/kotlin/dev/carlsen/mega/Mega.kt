@file:Suppress("MemberVisibilityCanBePrivate")

package dev.carlsen.mega

import dev.carlsen.mega.dto.DownloadMsg
import dev.carlsen.mega.dto.DownloadResp
import dev.carlsen.mega.dto.ErrorMsg
import dev.carlsen.mega.dto.Events
import dev.carlsen.mega.dto.FSEvent
import dev.carlsen.mega.dto.FSNode
import dev.carlsen.mega.dto.FileAttr
import dev.carlsen.mega.dto.FileAttrMsg
import dev.carlsen.mega.dto.FileDeleteMsg
import dev.carlsen.mega.dto.FilesMsg
import dev.carlsen.mega.dto.FilesResp
import dev.carlsen.mega.dto.GenericEvent
import dev.carlsen.mega.dto.LoginMsg
import dev.carlsen.mega.dto.LoginResp
import dev.carlsen.mega.dto.MoveFileMsg
import dev.carlsen.mega.dto.PfaMsg
import dev.carlsen.mega.dto.PreloginMsg
import dev.carlsen.mega.dto.PreloginResp
import dev.carlsen.mega.dto.QuotaMsg
import dev.carlsen.mega.dto.QuotaResp
import dev.carlsen.mega.dto.UfaFetchMsg
import dev.carlsen.mega.dto.UfaMsg
import dev.carlsen.mega.dto.UfaResp
import dev.carlsen.mega.dto.UploadCompleteMsg
import dev.carlsen.mega.dto.UploadCompleteMsg.UploadNode
import dev.carlsen.mega.dto.UploadCompleteResp
import dev.carlsen.mega.dto.UploadMsg
import dev.carlsen.mega.dto.UploadResp
import dev.carlsen.mega.model.MegaException
import dev.carlsen.mega.model.MegaFS
import dev.carlsen.mega.model.Node
import dev.carlsen.mega.model.NodeMeta
import dev.carlsen.mega.model.NodeType
import dev.carlsen.mega.transfer.ChunkSize
import dev.carlsen.mega.transfer.Download
import dev.carlsen.mega.transfer.Upload
import dev.carlsen.mega.util.CancellationToken
import dev.carlsen.mega.util.Hashcash
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.random.CryptographyRandom
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.DurationUnit
import kotlin.time.toDuration

/**
 * Progress callback for file transfers.
 * @param bytesTransferred Number of bytes transferred so far
 * @param totalBytes Total number of bytes to transfer
 */
typealias TransferProgressCallback = (bytesTransferred: Long, totalBytes: Long) -> Unit

class Mega(
    val baseUrl: String = API_URL,
    val retries: Int = RETRIES,
    val requestTimeout: Duration = TIMEOUT,
    val connectionTimeout: Duration = CONNECT_TIMEOUT,
    val megaLogger: MegaLogger = MegaLogger(),
    val userAgent: String = "kmp-mega",
    val maxConcurrentChunks: Int = 4,
    // Backoff for the long-lived pollEvents() event loop only — deliberately
    // separate from minSleepTime/maxSleepTime below, which apiRequest(),
    // Download and Upload use for their own short-lived retry loops (the
    // desktop HEIC/date backfill depends on those staying fast). pollEvents
    // runs for the lifetime of the session and, on a persistent failure such
    // as Android's occasional DNS resolution gap for g.api.mega.co.nz, the
    // old 10ms/5s doubling settled into a steady-state retry every 5s
    // forever — hundreds of requests per session, starving the shared
    // httpClient/apiMu enough to stall unrelated calls (thumbnails, the
    // repair loop) on the same Mega instance. A session-loop failing this
    // long is not "retry fast", it's "come back later": default to minutes,
    // not seconds, and let callers override per platform if needed.
    val pollMinSleepTime: Duration = POLL_MIN_SLEEP,
    val pollMaxSleepTime: Duration = POLL_MAX_SLEEP,
    // The default httpClient below builds a plain HttpClient with no engine
    // block, which picks up whatever ktor-client-* engine happens to be on
    // the classpath with zero platform tuning — notably missing the
    // Android OkHttp engine's DNS-over-HTTPS fallback (see Http.android.kt)
    // for the observed UnknownHostException on g.api.mega.co.nz. Passing an
    // engine here makes Mega use the app's own platform createHttpClient()
    // engine instead, while keeping this class's own plugin stack
    // (UserAgent, Logging, ContentNegotiation) below intact.
    engine: HttpClientEngine? = null,
) {
    init {
        // MEGA's event long-poll "wait" host (w.api.mega.co.nz, used by
        // pollEvents below) only offers legacy non-forward-secret TLS_RSA_*
        // cipher suites. The JDK (since 8u161/JDK 9, still true on 21)
        // disables that whole family by default via the
        // jdk.tls.disabledAlgorithms security property, so every poll cycle
        // failed its handshake with "Received fatal alert: handshake_failure"
        // and the poller spun in a tight error/backoff loop forever. That
        // starved the shared session badly enough that unrelated requests on
        // this same Mega instance (e.g. the HEIC repair loop) eventually
        // stopped making progress too, until the process was restarted.
        //
        // Re-enabling TLS_RSA_* only widens what this JVM *can* negotiate;
        // it does not weaken any connection where a stronger suite is also
        // offered, since the client still prefers ECDHE suites first. Done
        // once, idempotently, the first time a Mega client is built.
        allowLegacyTlsRsaCipherSuites()
    }
    // Sequence number
    private var sn: Long = 0

    // Server state sn
    private var ssn: String = ""

    // Session ID
    private var sessionId: String = ""

    // Master key
    private var masterKey: ByteArray = ByteArray(0)

    // Filesystem object
    private val fileSystem: MegaFS = MegaFS()

    // HTTP Client
    private val httpClientConfig: HttpClientConfig<*>.() -> Unit = {
        expectSuccess = false
        install(UserAgent) {
            agent = userAgent
        }
        install(HttpTimeout) {
            requestTimeoutMillis = requestTimeout.inWholeMilliseconds
            connectTimeoutMillis = connectionTimeout.inWholeMilliseconds
            socketTimeoutMillis = requestTimeout.inWholeMilliseconds
        }
        install(Logging) {
            logger = object : Logger {
                override fun log(message: String) {
                    megaLogger.d("HTTP Client: $message")
                    println("HTTP Client: $message")
                }
            }
            level = when (megaLogger.minLogLevel) {
                MegaLogLevel.VERBOSE -> {
                    LogLevel.BODY
                }
                MegaLogLevel.DEBUG -> {
                    LogLevel.HEADERS
                }
                else -> {
                    LogLevel.INFO
                }
            }
        }
        install(ContentNegotiation) {
            json(Json {
                prettyPrint = true
                isLenient = true
                ignoreUnknownKeys = true
            })
        }
    }

    // [engine], when supplied, carries the app's own platform tuning (see the
    // constructor doc above) while this class's plugin stack above still
    // applies on top of it either way.
    internal var httpClient: HttpClient = if (engine != null) {
        HttpClient(engine, httpClientConfig)
    } else {
        HttpClient(httpClientConfig)
    }

    // Serialize the API requests
    private val apiMu = Mutex()

    // Polling
    private val coroutineContext = Dispatchers.IO + SupervisorJob()
    private val scope = CoroutineScope(coroutineContext)
    private var pollJob: Job? = null

    companion object {
        const val API_URL = "https://g.api.mega.co.nz"
        const val RETRIES = 10
        val TIMEOUT = 10.toDuration(DurationUnit.SECONDS)
        val CONNECT_TIMEOUT = 5.toDuration(DurationUnit.SECONDS)
        val minSleepTime = 10.toDuration(DurationUnit.MILLISECONDS) // for retries
        val maxSleepTime = 5.toDuration(DurationUnit.SECONDS) // for retries

        // pollEvents()'s own backoff (see the Mega constructor doc above).
        // Exponential in minutes, not milliseconds, so a persistent failure
        // (DNS, offline, MEGA outage) settles into occasional check-ins
        // instead of a steady drumbeat of failing requests.
        val POLL_MIN_SLEEP = 1.toDuration(DurationUnit.MINUTES)
        val POLL_MAX_SLEEP = 30.toDuration(DurationUnit.MINUTES)

        // MEGA's "-3"/"-4" ("try again" / rate limit) responses to the `cs`
        // API are not transient network failures: they are MEGA explicitly
        // saying to wait and retry later. Observed during the HEIC repair
        // backfill, these needed much longer than the ~10s that RETRIES
        // doublings of minSleepTime/maxSleepTime allow — exhausting that
        // budget just threw into the caller's own immediate retry, which hit
        // the same still-active rate limit again, over and over, for many
        // minutes, invisibly (the per-attempt log line is megaLogger.d(),
        // below the default INFO level). See apiRequest's dedicated backoff.
        val rateLimitMinSleep = 5.toDuration(DurationUnit.SECONDS)
        val rateLimitMaxSleep = 60.toDuration(DurationUnit.SECONDS)
        const val RATE_LIMIT_RETRIES = 12

        private var tlsRsaAllowed = false

        /**
         * Removes TLS_RSA_* from the JVM-wide jdk.tls.disabledAlgorithms
         * security property, if present. See the class init block for why.
         * No-op (and harmless) on platforms, such as Android/Conscrypt, that
         * do not consult this Sun JSSE property.
         */
        private fun allowLegacyTlsRsaCipherSuites() {
            if (tlsRsaAllowed) return
            tlsRsaAllowed = true
            runCatching {
                val current = java.security.Security.getProperty("jdk.tls.disabledAlgorithms") ?: return
                if (!current.contains("TLS_RSA_*")) return
                val patched = current
                    .replace("TLS_RSA_*, ", "")
                    .replace(", TLS_RSA_*", "")
                    .replace("TLS_RSA_*", "")
                java.security.Security.setProperty("jdk.tls.disabledAlgorithms", patched)
            }
        }
    }

    /**
     * Logs in a user with the provided email, password, and optional MFA code.
     *
     * @param email The email address of the user.
     * @param password The password of the user.
     * @param mfa The multi-factor authentication code, if applicable.
     * @throws MegaException If the login process fails.
     */
    @OptIn(DelicateCryptographyApi::class)
    suspend fun login(email: String, password: String, mfa: String? = null) {

        // preLogin
        val loginEmail = email.lowercase()

        val preLoginMsg = PreloginMsg(
            cmd = "us0",
            user = loginEmail,
        )

        val res = apiRequest(Json.encodeToString(listOf(preLoginMsg)))
        val preLoginResponse = Json.decodeFromString<List<PreloginResp>>(res)

        val accountSalt = if (preLoginResponse[0].version == 0) {
            throw MegaException("prelogin: no version returned")
        } else if (preLoginResponse[0].version > 2) {
            throw MegaException("prelogin: version ${preLoginResponse[0].version} account not supported")
        } else if (preLoginResponse[0].version == 2) {
            val salt = preLoginResponse[0].salt
            if (salt.isNullOrEmpty()) {
                throw MegaException("prelogin: no salt returned")
            }
            MegaUtils.base64urlDecode(salt)
        } else ByteArray(8)

        val accountVersion = preLoginResponse[0].version

        // login
        var passKey = MegaUtils.passwordKey(password)
        val userHandle = MegaUtils.stringHash(loginEmail, passKey)

        val loginMsg = if (accountVersion == 1) LoginMsg(
            cmd = "us",
            user = loginEmail,
            mfa = mfa,
            handle = userHandle,
            sessionKey = null,
        ) else {
            val derivedKey = MegaUtils.deriveKey(password, accountSalt)
            val sk = CryptographyRandom.nextBytes(16)
            passKey = derivedKey.first

            LoginMsg(
                cmd = "us",
                user = loginEmail,
                mfa = mfa,
                handle = MegaUtils.base64urlEncode(derivedKey.second),
                sessionKey = MegaUtils.base64urlEncode(sk),
            )
        }

        val result = apiRequest(Json.encodeToString(listOf(loginMsg)))
        val loginResponse = Json.decodeFromString<List<LoginResp>>(result)
        val encryptedMasterKey = MegaUtils.base64urlDecode(loginResponse[0].key)

        val provider = CryptographyProvider.Default
        val aes = provider.get(AES.ECB)
        val aesKey = aes.keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, passKey)
        val cipher = aesKey.cipher(padding = false)

        masterKey = cipher.decrypt(encryptedMasterKey)
        sessionId = MegaUtils.decryptSessionId(loginResponse[0].privk, loginResponse[0].csid, masterKey)

        loadFileSystem()

        pollJob = scope.launch {
            pollEvents()
        }
    }

    /**
     * Logs in a user using a session key.
     *
     * @param sessionKey The base64 encoded session key.
     * @throws MegaException If the login process fails.
     */
    @OptIn(ExperimentalEncodingApi::class)
    suspend fun fastLogin(sessionKey: String) {
        val session = Base64.UrlSafe.decode(sessionKey)
        masterKey = session.copyOf(16)
        sessionId = session.copyOfRange(16, session.size).decodeToString()

        loadFileSystem()

        pollJob = scope.launch {
            pollEvents()
        }
    }

    /**
     * Dumps the current session as a base64 encoded string.
     *
     * @return The base64 encoded session string, or null if the master key is empty.
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun dumpSession(): String? {
        if (masterKey.isEmpty()) {
            return null
        }

        val sidBytes = sessionId.encodeToByteArray()
        val session = ByteArray(masterKey.size + sidBytes.size)
        masterKey.copyInto(session)
        sidBytes.copyInto(session, masterKey.size)
        return Base64.UrlSafe.encode(session)
    }

    /**
     * Logs out the user by resetting the session and stopping the polling job.
     *
     * This function performs the following actions:
     * 1. Resets the sequence number (`sn`) to 0.
     * 2. Clears the server state sequence number (`ssn`).
     * 3. Clears the session ID (`sid`).
     * 4. Cancels and waits for the polling job to complete.
     *
     * @throws Exception if an error occurs while cancelling the polling job.
     */
    suspend fun logout() {
        //accountSalt = ByteArray(0)
        sn = 0
        ssn = ""
        sessionId = ""
        //k = ByteArray(0)
        //uh = ByteArray(0)
        pollJob?.cancel()
        pollJob?.join()
    }

    /**
     * Get quota information from Mega
     *
     * @return QuotaResp containing storage and transfer quota information
     * @throws MegaException if request fails
     */
    suspend fun getQuota(): QuotaResp {
        // Create the quota request message
        val msg = QuotaMsg(
            cmd = "uq",
            xfer = 1,
            strg = 1
        )

        try {
            // Convert message to JSON and send the request
            val request = Json.encodeToString(arrayOf(msg))
            val result = apiRequest(request)

            // Parse the response
            return Json.decodeFromString<List<QuotaResp>>(result)[0]
        } catch (e: Exception) {
            when (e) {
                is MegaException -> throw e
                else -> throw MegaException("Failed to get quota information: ${e.message}")
            }
        }
    }

    /**
     * Retrieves the filesystem object.
     *
     * @return The `MegaFS` object representing the filesystem.
     */
    fun getFileSystem(): MegaFS {
        return fileSystem
    }

    /**
     * Retrieves a node from the filesystem by its hash.
     *
     * @param hash The hash of the node to retrieve.
     * @return The node corresponding to the given hash, or null if no such node exists.
     */
    suspend fun getNodeByHash(hash: String): Node? {
        // fileSystem.lookup is a plain HashMap mutated under fileSystem.mutex
        // by pollEvents()'s background add/update/delete handlers (which fire
        // for our own uploads/deletes as MEGA echoes them back). Reading it
        // without that same lock is a data race on the map's internal
        // structure, not just a staleness risk: during a loop of many
        // uploads+deletes sharing one parent folder, concurrent poll events
        // landed mid-lookup and surfaced as every later call spuriously
        // throwing "node not found", not just this one.
        return fileSystem.hashLookup(hash)
    }

    /**
     * Retrieves the children of the specified node.
     *
     * @param node The node whose children are to be retrieved.
     * @return A list of child nodes of the specified node.
     */
    suspend fun getChildren(node: Node): List<Node> {
        // node.getChildren() used to be read directly off the live Node,
        // completely unlocked - the same class of bug as the two already
        // fixed in getNodeByHash/processDeleteNode, except here the writer
        // side (addFSNode's parent.removeChild()/addChild()) mutates that
        // exact MutableList under fileSystem.mutex on every single add/update
        // event pollEvents() receives (including echoes of our own uploads
        // and deletes). Callers like updateDateManifestForEdit() and the
        // upload-dedup check in MegaUploadTarget call this on every single
        // repair/upload iteration, so this was racing pollEvents() on every
        // item - a strong candidate for nodes spuriously vanishing/duplicating
        // during bulk operations. fileSystem.getChildren() already does this
        // correctly under lock; route through it instead of the raw node.
        return fileSystem.getChildren(node)
    }

    /**
     * Create a directory in the filesystem
     *
     * @param name Name of the directory to create
     * @param parent Parent node where directory will be created
     * @return The created Node
     */
    suspend fun createDir(name: String, parent: Node?): Node {
        parent ?: throw MegaException("Parent node cannot be null")

        // Generate random compression key
        val compkey = IntArray(6) { Random.nextInt() }

        // Create master AES cipher
        val masterAes = MegaUtils.getAesECBCipher(key = masterKey)

        // Create file attributes
        val attr = FileAttr(name = name)
        val ukey = MegaUtils.a32ToBytes(compkey.sliceArray(0 until 4))

        // Encrypt attributes with key
        val attrData = MegaUtils.encryptAttr(ukey, attr)

        // Encrypt the key with master key
        val encryptedKey = ByteArray(ukey.size)
        MegaUtils.blockEncrypt(masterAes, encryptedKey, ukey)

        // Set the encrypted attributes and key in the message
        val msg = UploadCompleteMsg(
            cmd = "p",
            t = parent.hash,
            i = MegaUtils.randString(10),
            n = listOf(
                UploadNode(
                    h = "xxxxxxxx",
                    t = NodeType.FOLDER,
                    a = attrData,
                    k = MegaUtils.base64urlEncode(encryptedKey)
                )
            )
        )

        // Serialize and send request
        val request = Json.encodeToString(arrayOf(msg))
        val result = apiRequest(request)

        // Parse response
        val response = Json.decodeFromString<List<UploadCompleteResp>>(result)

        // Add the created node to our filesystem
        return addFSNode(response[0].f[0]) ?: throw MegaException("Failed to create directory")

    }

    /**
     * Rename a file or folder
     *
     * @param src The node to rename
     * @param name New name for the node
     * @throws MegaException if something goes wrong during the operation
     */
    suspend fun rename(src: Node?, name: String) {
        // Acquire lock to ensure thread safety during operation
        fileSystem.mutex.withLock {
            // Check if source node is valid
            src ?: throw MegaException("Source node cannot be null")

            // Create AES cipher with master key
            val masterAes = MegaUtils.getAesECBCipher(masterKey)

            // Create file attribute with new name
            val attr = FileAttr(name = name)

            // Encrypt the attributes with node's key
            val attrData = try {
                MegaUtils.encryptAttr(src.meta.key, attr)
            } catch (e: Exception) {
                throw MegaException("Failed to encrypt attributes: ${e.message}")
            }

            // Encrypt the node's key with master key
            val key = ByteArray(src.meta.compkey.size)
            try {
                MegaUtils.blockEncrypt(masterAes, key, src.meta.compkey)
            } catch (e: Exception) {
                throw MegaException("Failed to encrypt key: ${e.message}")
            }

            // Create the message to send to API
            val msg = FileAttrMsg(
                cmd = "a",
                attr = attrData,
                key = MegaUtils.base64urlEncode(key),
                n = src.hash,
                i = MegaUtils.randString(10)
            )

            // Serialize the message and send request
            val req = Json.encodeToString(listOf(msg))


            // Send API request
            apiRequest(req)

            // Update node's name on success
            src.name = name
        }
    }

    /**
     * Move a file from one location to another
     *
     * @param src The node to move
     * @param parent The destination parent node
     */
    suspend fun move(src: Node?, parent: Node?) {
        // Acquire lock to ensure thread safety during operation
        fileSystem.mutex.withLock {
            // Check arguments
            if (src == null || parent == null) {
                throw MegaException("Source or parent node cannot be null")
            }

            // Create the move file message
            val msg = MoveFileMsg(
                cmd = "m",
                n = src.hash,
                t = parent.hash,
                i = MegaUtils.randString(10)
            )

            try {
                // Serialize message to JSON and send API request
                val request = Json.encodeToString(arrayOf(msg))
                apiRequest(request)

                // Update local filesystem structure
                if (src.parent != null) {
                    src.parent?.removeChild(src)
                }

                parent.addChild(src)
                src.parent = parent

            } catch (e: Exception) {
                throw when (e) {
                    is MegaException -> e
                    else -> MegaException("Move operation failed: ${e.message}")
                }
            }
        }
    }

    /**
     * Delete a file or directory from filesystem
     *
     * @param node The node to delete
     * @param destroy If true, permanently delete; if false, move to trash
     * @return null on success, exception on error
     */
    suspend fun delete(node: Node?, destroy: Boolean = false) {
        // Check arguments
        node ?: throw MegaException("Node cannot be null")

        // If not destroying, move to trash
        if (!destroy) {
            return move(node, fileSystem.trash)
        }

        // Get lock to ensure thread safety
        fileSystem.mutex.withLock {
            try {
                // Create delete message
                val msg = FileDeleteMsg(
                    cmd = "d",
                    n = node.hash,
                    i = MegaUtils.randString(10)
                )

                // Serialize and send request
                val request = Json.encodeToString(arrayOf(msg))
                apiRequest(request)

                // Remove from local filesystem
                val parent = fileSystem.lookup[node.hash]
                parent?.removeChild(node)
                fileSystem.lookup.remove(node.hash)
            } catch (e: Exception) {
                throw when (e) {
                    is MegaException -> e
                    else -> MegaException("Delete operation failed: ${e.message}")
                }
            }
        }
    }

    /**
     * Download file and output bytes to Sink
     *
     * @param src Source node to download
     * @param fileOutputSink Sink to write file to
     * @param cancellationToken Cancellation token to cancel the download
     * @param onProgress Optional progress callback (bytesTransferred, totalBytes)
     * @throws MegaException If the download process fails.
     */
    suspend fun downloadFile(
        src: Node, 
        fileOutputSink: Sink, 
        cancellationToken: CancellationToken,
        onProgress: TransferProgressCallback? = null
    ) {
        try {
            val download = newDownload(src)
            val totalChunks = download.chunks()
            val totalBytes = src.size
            var bytesTransferred = 0L
            
            if (totalChunks == 0) {
                download.finish()
                onProgress?.invoke(0, totalBytes)
                return
            }
            
            // Process chunks in batches for parallel downloading
            val chunkIds = (0 until totalChunks).toList()
            
            chunkIds.chunked(maxConcurrentChunks).forEach { batch ->
                // Check cancellation before processing batch
                cancellationToken.throwIfCancellationRequested()
                
                // Download chunks in parallel on IO dispatcher
                val downloadedChunks = coroutineScope {
                    batch.map { id ->
                        async(Dispatchers.IO) {
                            download.downloadChunk(id)
                        }
                    }.awaitAll()
                }
                
                // Write chunks in order and report progress
                downloadedChunks.forEach { chunk ->
                    // Check cancellation before writing
                    cancellationToken.throwIfCancellationRequested()
                    
                    fileOutputSink.write(chunk)
                    bytesTransferred += chunk.size
                    onProgress?.invoke(bytesTransferred, totalBytes)
                }
            }
            
            download.finish()
        } catch (e: Exception) {
            throw when (e) {
                is CancellationException -> e
                is MegaException -> e
                else -> MegaException("Download failed: ${e.message}", e)
            }
        } finally {
            // Close the file
            runCatching { fileOutputSink.close() }
        }
    }

    /**
     * Uploads a file to the specified destination node.
     *
     * @param destNode The destination node where the file will be uploaded.
     * @param name The name of the file to be uploaded.
     * @param fileSize The size of the file to be uploaded.
     * @param fileInputSource The source from which the file data will be read.
     * @param cancellationToken The cancellation token to cancel the upload.
     * @param onProgress Optional progress callback (bytesTransferred, totalBytes)
     * @return The uploaded Node.
     * @throws MegaException If the upload process fails.
     */
    suspend fun uploadFile(
        destNode: Node,
        name: String,
        fileSize: Long,
        fileInputSource: Source,
        cancellationToken: CancellationToken,
        onProgress: TransferProgressCallback? = null
    ): Node {
        if (name.isEmpty()) throw MegaException("File name cannot be empty")
        if (fileSize < 0) throw MegaException("File size must be greater than or equal to 0")
        if (!destNode.isFolder && destNode.nodeType != NodeType.ROOT) throw MegaException("Destination node must be a folder")

        try {
            val upload = newUpload(destNode, name, fileSize)
            val totalChunks = upload.chunks()
            var bytesTransferred = 0L
            
            if (totalChunks == 0) {
                val fsNode = upload.finish()
                val node = addFSNode(fsNode)
                onProgress?.invoke(0, fileSize)
                return node ?: throw MegaException("Failed to add node to filesystem")
            }
            
            // Process chunks in batches: read → encrypt → upload (pipelined)
            val chunkIds = (0 until totalChunks).toList()
            val readMutex = Mutex()  // Source is not thread-safe
            
            chunkIds.chunked(maxConcurrentChunks).forEach { batch ->
                cancellationToken.throwIfCancellationRequested()

                // Read every chunk in this batch sequentially and in id order
                // first: fileInputSource is a single forward-only stream, so
                // launching the reads themselves inside concurrent coroutines
                // (as a previous version of this code did) let the dispatcher
                // interleave them in whatever order it scheduled, handing
                // chunk N's bytes to chunk M's upload. That silently wrote
                // permuted chunks to MEGA with no error anywhere — the read
                // succeeds, the upload succeeds, only the resulting file is
                // scrambled. Keeping the read on this single coroutine, then
                // fanning the encrypt+upload step out in parallel, preserves
                // correctness while keeping the network parallelism.
                val chunks = batch.map { id ->
                    val (_, chunkSize) = upload.chunkLocation(id)
                    id to readMutex.withLock { fileInputSource.readByteArray(chunkSize) }
                }

                val uploadedSizes = coroutineScope {
                    chunks.map { (id, chunk) ->
                        async(Dispatchers.IO) {
                            upload.uploadChunk(id, chunk)
                            chunk.size.toLong()
                        }
                    }.awaitAll()
                }
                
                // Report progress after batch completes
                uploadedSizes.forEach { size ->
                    bytesTransferred += size
                    onProgress?.invoke(bytesTransferred, fileSize)
                }
            }
            
            val fsNode = upload.finish()
            val node = addFSNode(fsNode)
            return node ?: throw MegaException("Failed to add node to filesystem")
        } catch (e: Exception) {
            throw when (e) {
                is CancellationException -> e
                is MegaException -> e
                else -> MegaException("Upload failed: ${e.message}", e)
            }
        } finally {
            // Close the file
            runCatching { fileInputSource.close() }
        }
    }

    internal suspend fun apiRequest(json: String): String {
        // Serialize the API requests
        return apiMu.withLock {
            try {
                val url = buildString {
                    append("${baseUrl}/cs?id=${sn}")
                    if (sessionId.isNotEmpty()) {
                        append("&sid=$sessionId")
                    }
                }

                var sleepTime = minSleepTime // Initial backoff time
                var result: String? = null
                var lastError: Exception? = null

                // MEGA's -3/-4 ("try again" / rate limit) responses mean the
                // server is deliberately throttling this account, not that
                // the request itself failed. They used to share the ordinary
                // short min/maxSleepTime backoff and retry budget, which
                // could burn through all `retries` attempts in well under a
                // second of simulated delay and then surface as a generic
                // failure to the caller — which in the HEIC repair backfill
                // just retried the whole operation immediately, hitting the
                // same still-active throttle again, for many minutes, with
                // no visible log line (the per-attempt message is
                // megaLogger.d(), below the default INFO level). Rate
                // limiting now gets its own longer budget and backoff, and
                // is logged at WARNING so a long throttled stretch is
                // visible instead of looking like a silent stall.
                var rateLimited = false
                var rateLimitAttempt = 0

                // Retry loop
                for (i in 0..(retries + RATE_LIMIT_RETRIES)) {
                    try {
                        if (i > 0) {
                            if (rateLimited) {
                                rateLimitAttempt++
                                megaLogger.w(
                                    "MEGA rate-limited this request (attempt $rateLimitAttempt/$RATE_LIMIT_RETRIES), " +
                                        "backing off ${sleepTime.inWholeMilliseconds}ms: ${lastError?.message}",
                                )
                            } else {
                                megaLogger.d("Retry API request $i/${retries}: ${lastError?.message}")
                            }
                            delay(sleepTime)
                            val cap = if (rateLimited) rateLimitMaxSleep else maxSleepTime
                            sleepTime = (sleepTime.inWholeMilliseconds * 2).coerceAtMost(cap.inWholeMilliseconds).toDuration(DurationUnit.MILLISECONDS)
                        }

                        var response: HttpResponse = httpClient.post(url) {
                            contentType(ContentType.Application.Json)
                            setBody(json)
                        }

                        // Handle 402 Payment Required status with hashcash challenge
                        if (response.status.value == 402) {
                            sleepTime = minSleepTime
                            rateLimited = false
                            val hashCashHeader = response.headers["X-Hashcash"]
                            if (hashCashHeader.isNullOrEmpty()) {
                                continue
                            }

                            // Parse hashcash header
                            val hashcash = Hashcash.parse(hashCashHeader) ?: continue

                            // Generate hashcash response
                            val token = hashcash.second
                            val cashValue = try {
                                Hashcash.solve(token, hashcash.first, 300000 )
                            } catch (e: Exception) {
                                megaLogger.d("Failed to solve hashcash challenge: ${e.message}")
                                continue
                            }

                            if (cashValue.isNullOrEmpty()) {
                                megaLogger.d("Failed to solve hashcash challenge: no solution found")
                                continue
                            }

                            // Create a new request with the hashcash header
                            response = httpClient.post(url) {
                                contentType(ContentType.Application.Json)
                                setBody(json)
                                headers {
                                    append("X-Hashcash", "1:$token:$cashValue")
                                }
                            }
                            if (response.status.value == 402) {
                                continue
                            }
                        }

                        // Check status code
                        if (response.status.value != 200) {
                            throw MegaException("Http Status: ${response.status.value}")
                        }

                        val responseBody = response.bodyAsText()

                        // Check for error messages in short responses
                        if (responseBody == "-3" || responseBody == "-4") {
                            lastError = MegaException(
                                if (responseBody == "-3") MegaError.EAGAIN.message else MegaError.ERATELIMIT.message,
                                code = responseBody.toInt(),
                            )
                            if (!rateLimited) {
                                rateLimited = true
                                sleepTime = rateLimitMinSleep
                            }
                            continue
                        }
                        if (responseBody.length < 6) {
                            try {
                                val errorMsg = Json.decodeFromString<List<ErrorMsg>>(responseBody)
                                errorMsg.firstOrNull()?.let { err ->
                                    MegaError.parseError(err)?.let { throw it }
                                }
                            } catch (_: SerializationException) {
                                try {
                                    val errorMsg = Json.decodeFromString<ErrorMsg>(responseBody)
                                    MegaError.parseError(errorMsg)?.let { throw it }
                                } catch (_: SerializationException) {
                                    // do nothing
                                }
                            }
                        }

                        // Success
                        result = responseBody
                        break
                    } catch (e: Exception) {
                        lastError = e
                        val code = (e as? MegaException)?.code
                        if (code == MegaError.EAGAIN.code || code == MegaError.ERATELIMIT.code) {
                            // Only retry on certain errors
                            if (!rateLimited) {
                                rateLimited = true
                                sleepTime = rateLimitMinSleep
                            }
                            continue
                        }
                    }
                }

                // Increment sequence number
                sn++
                result ?: throw lastError ?: MegaException("API request failed after retries")
            } catch (e: Exception) {
                throw when (e) {
                    is MegaException -> e
                    else -> MegaException("API request failed: ${e.message}", e)
                }
            }
        }
    }

    private suspend fun loadFileSystem() {
        val msg = FilesMsg(
            cmd = "f",
            c = 1,
        )

        val result = apiRequest(Json.encodeToString(listOf(msg)))
        val filesResponse = Json.decodeFromString<List<FilesResp>>(result)

        for (sk in filesResponse[0].ok) {
            fileSystem.skmap[sk.handle] = sk.key
        }

        for (itm in filesResponse[0].f) {
            try {
                addFSNode(itm)
            } catch (_: Exception) {
                megaLogger.d("Couldn't decode FSNode: $itm")
                continue
            }
        }

        ssn = filesResponse[0].sn
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private suspend fun addFSNode(itm: FSNode): Node? {
        var compKey: IntArray? = null
        var key: IntArray? = null
        var attr = FileAttr(name = "")
        var node: Node?
        var parent: Node?

        val masterAes = MegaUtils.getAesECBCipher(masterKey)

        when {
            itm.type == NodeType.FOLDER || itm.type == NodeType.FILE -> {
                val args = itm.key?.split(":")
                if (args == null || args.size < 2) {
                    throw MegaException("not enough args in item.Key: ${itm.key}")
                }
                val itemUser = args[0]
                var itemKey = args[1]
                val itemKeyParts = itemKey.split("/")
                if (itemKeyParts.size >= 2) {
                    itemKey = itemKeyParts[0]
                    // the other part is maybe a share key handle?
                }


                when {
                    // File or folder owned by current user
                    itemUser == itm.user -> {
                        val buf = try {
                            MegaUtils.base64urlDecode(itemKey)
                        } catch (_: Exception) {
                            throw MegaException("Failed to decode key")
                        }

                        try {
                            MegaUtils.blockDecrypt(masterAes, buf, buf)
                            compKey = MegaUtils.bytesToA32(buf)
                        } catch (e: Exception) {
                            throw MegaException("Failed to decrypt key: ${e.message}")
                        }
                    }

                    // Shared folder
                    !itm.sharingUser.isNullOrEmpty() -> {
                        // https://github.com/meganz/sdk/blob/master/src/megaclient.cpp#L10089
                        val buf = try {
                            MegaUtils.base64urlDecode(itemKey)
                        } catch (_: Exception) {
                            throw MegaException("Failed to decode shared key")
                        }

                        try {
                            fileSystem.skmap[itm.handle] = itemKey
                            MegaUtils.blockDecrypt(masterAes, buf, buf)
                            compKey = MegaUtils.bytesToA32(buf)
                        } catch (e: Exception) {
                            throw MegaException("Failed to process shared folder: ${e.message}")
                        }
                    }

                    // Shared file
                    else -> {
                        val k = fileSystem.skmap[itemUser] ?: throw MegaException("couldn't find decryption key for shared file")

                        try {
                            val b = MegaUtils.base64urlDecode(k)
                            MegaUtils.blockDecrypt(masterAes, b, b)
                            val block = MegaUtils.getAesECBCipher(b)

                            val buf = MegaUtils.base64urlDecode(itemKey)
                            MegaUtils.blockDecrypt(block, buf, buf)
                            compKey = MegaUtils.bytesToA32(buf)
                        } catch (e: Exception) {
                            throw MegaException("Failed to process shared file: ${e.message}")
                        }
                    }
                }

                key = when {
                    itm.type == NodeType.FILE -> {
                        if (compKey.size < 8) {
                            megaLogger.d("Ignoring item: compkey too short (${compKey.size}): $itm")
                            return null
                        }
                        intArrayOf(
                            compKey[0] xor compKey[4],
                            compKey[1] xor compKey[5],
                            compKey[2] xor compKey[6],
                            compKey[3] xor compKey[7]
                        )
                    }

                    else -> compKey
                }

                try {
                    val bkey = MegaUtils.a32ToBytes(key)
                    attr = MegaUtils.decryptAttr(bkey, itm.attr)
                } catch (e: Exception) {
                    megaLogger.d("Failed to decrypt attribute: ${e.message}")
                    attr = FileAttr(name = "BAD ATTRIBUTE")
                }
            }
        }

        // Using mutex for filesystem operations
        fileSystem.mutex.withLock {
            // Look up existing node or create new one
            node = fileSystem.lookup[itm.handle]
            if (node == null) {
                node = Node(
                    nodeType = itm.type,
                    size = itm.fileSize ?: 0,
                    timestamp = kotlin.time.Instant.fromEpochSeconds(itm.ts)
                )
                fileSystem.lookup[itm.handle] = node
            }

            // Handle parent node
            parent = fileSystem.lookup[itm.parent]
            if (parent != null) {
                parent.removeChild(node)
                parent.addChild(node)
            } else if (itm.parent.isNotEmpty()) {
                parent = Node(
                    children = mutableListOf(node),
                    nodeType = NodeType.FOLDER
                )
                fileSystem.lookup[itm.parent] = parent
            }

            // Handle node metadata based on type
            when (itm.type) {
                NodeType.FILE -> {
                    val meta = NodeMeta()
                    meta.key = MegaUtils.a32ToBytes(key!!)
                    meta.iv = MegaUtils.a32ToBytes(intArrayOf(compKey!![4], compKey[5], 0, 0))
                    meta.mac = MegaUtils.a32ToBytes(intArrayOf(compKey[6], compKey[7]))
                    meta.compkey = MegaUtils.a32ToBytes(compKey)
                    node.meta = meta
                    node.fileAttrString = itm.fa
                }

                NodeType.FOLDER -> {
                    val meta = NodeMeta()
                    meta.key = MegaUtils.a32ToBytes(key!!)
                    meta.compkey = MegaUtils.a32ToBytes(compKey!!)
                    node.meta = meta
                }

                NodeType.ROOT -> {
                    attr = FileAttr(name = "Cloud Drive")
                    fileSystem.root = node
                }

                NodeType.INBOX -> {
                    attr = FileAttr(name = "InBox")
                    fileSystem.inbox = node
                }

                NodeType.TRASH -> {
                    attr = FileAttr(name = "Trash")
                    fileSystem.trash = node
                }
            }

            // Handle shared directories
            if (itm.sharingUser?.isNotEmpty() == true) {
                fileSystem.sroots.add(node)
            }

            // Set final node properties
            node.name = attr.name
            node.hash = itm.handle
            node.parent = parent
            node.nodeType = itm.type

            return node
        }
    }

    private suspend fun pollEvents() {
        var err: MegaException? = null
        var sleepTime = pollMinSleepTime // initial backoff time

        while (pollJob?.isActive == true) {
            try {
                if (err != null) {
                    megaLogger.d("pollEvents: error from server: ${err.message}")
                    sleepTime = (sleepTime.inWholeMilliseconds * 2).coerceAtMost(pollMaxSleepTime.inWholeMilliseconds).milliseconds
                } else {
                    // reset sleep time to minimum on success
                    sleepTime = pollMinSleepTime
                }
                delay(sleepTime)

                val url = "${baseUrl}/sc?sn=$ssn&sid=$sessionId"

                val response = try {
                    httpClient.post(url) {
                        contentType(ContentType.Application.Json)
                    }
                } catch (e: Exception) {
                    megaLogger.d("pollEvents: Error fetching status: ${e.message}")
                    err = MegaException(e.message, e.cause)
                    continue
                }

                if (response.status.value != 200) {
                    megaLogger.d("pollEvents: Error from server: ${response.status.value}")
                    err = MegaException("HTTP status: ${response.status.value}")
                    continue
                }

                val buf = response.bodyAsText()

                // First attempt to parse as an array
                try {
                    val events = Json.decodeFromString<Events>(buf)

                    // If wait URL is set, then fetch it and continue - we
                    // don't expect anything else if we have a wait URL
                    if (events.w?.isNotEmpty() == true) {
                        if (events.e.isNotEmpty()) {
                            megaLogger.d("pollEvents: Unexpected event with w set: $buf")
                        }

                        try {
                            // MEGA often hands back an http:// wait URL. On Android
                            // cleartext is blocked, and on desktop the global 5-minute
                            // request timeout made a stalled wait look like a frozen
                            // app. Upgrade to HTTPS and bound just this long-poll.
                            val waitUrl = if (events.w.startsWith("http://")) {
                                "https://${events.w.removePrefix("http://")}"
                            } else {
                                events.w
                            }
                            httpClient.get(waitUrl) {
                                timeout {
                                    requestTimeoutMillis = 30_000
                                    connectTimeoutMillis = 5_000
                                    socketTimeoutMillis = 30_000
                                }
                            }
                        } catch (e: Exception) {
                            // Just log and continue - not critical
                            delay(2000)
                            megaLogger.d("pollEvents: Error fetching wait URL: ${e.message}")
                        }

                        err = null
                        continue
                    }

                    events.sn?.let {
                        ssn = it
                    }

                    // For each event in the array, parse it
                    for (evRaw in events.e) {
                        // First attempt to unmarshal as an error message
                        try {
                            val errorMsg = Json.decodeFromJsonElement<ErrorMsg>(evRaw)
                            megaLogger.d("pollEvents: Error message received $evRaw")
                            val parsedError = MegaError.parseError(errorMsg)
                            if (parsedError != null) {
                                megaLogger.e("pollEvents: Event from server was error: ${parsedError.message}")
                            }
                            continue
                        } catch (_: Exception) {
                            // Not an error message, continue processing
                        }

                        // Now unmarshal as a generic event
                        try {
                            val genericEvent = Json.decodeFromJsonElement<GenericEvent>(evRaw)
                            megaLogger.d("pollEvents: Parsing event ${genericEvent.cmd}: $evRaw")

                            // Work out what to do with the event
                            when (genericEvent.cmd) {
                                "t" -> processAddNode(evRaw)      // node addition
                                "u" -> processUpdateNode(evRaw)   // node update
                                "d" -> processDeleteNode(evRaw)    // node deletion
                                "s", "s2" -> {}  // share addition/update/revocation
                                "c" -> {}        // contact addition/update
                                "k" -> {}        // crypto key request
                                "fa" -> {}       // file attribute update
                                "ua" -> {}       // user attribute update
                                "psts" -> {}     // account updated
                                "ipc" -> {}      // incoming pending contact request (to us)
                                "opc" -> {}      // outgoing pending contact request (from us)
                                "upci" -> {}     // incoming pending contact request update
                                "upco" -> {}     // outgoing pending contact request update
                                "ph" -> {}       // public links handles
                                "se" -> {}       // set email
                                "mcc" -> {}      // chat creation / peer's invitation / peer's removal
                                "mcna" -> {}     // granted / revoked access to a node
                                "uac" -> {}      // user access control
                                else -> {
                                    megaLogger.d("pollEvents: Unknown message ${genericEvent.cmd} received: $evRaw")
                                }
                            }

                        } catch (e: Exception) {
                            megaLogger.e("pollEvents: Couldn't parse event from server: ${e.message}: $evRaw", e)
                        }
                    }

                    err = null

                } catch (e: Exception) {
                    // Try parsing as a lone error message
                    try {
                        val errorMsg = Json.decodeFromString<ErrorMsg>(buf)
                        err = MegaError.parseError(errorMsg)
                        if (err?.code == MegaError.EAGAIN.code) {
                            // This is normal, just retry
                        } else if (err != null) {
                            megaLogger.e("pollEvents: Error received from server: ${err.message}")
                        }
                    } catch (_: Exception) {
                        megaLogger.e("pollEvents: Bad response received from server: $buf")
                        err = MegaException("Bad response from server", e.cause)
                    }
                }

            } catch (e: Exception) {
                // Catch any other exceptions to ensure the loop continues
                megaLogger.e("pollEvents: Unexpected error: ${e.message}")
                err = MegaException("Unexpected error: ${e.message}", e.cause)
            }
        }
    }

    private suspend fun processAddNode(evRaw: JsonElement) {
        try {
            val event = Json.decodeFromJsonElement<FSEvent>(evRaw)
            for (item in event.t?.files ?: emptyList()) {
                addFSNode(item)
            }
        } catch (e: Exception) {
            throw MegaException("Failed to process add node event: ${e.message}")
        }
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    private suspend fun processUpdateNode(evRaw: JsonElement) {
        try {
            val event = Json.decodeFromJsonElement<FSEvent>(evRaw)
            val node = fileSystem.hashLookup(event.n ?: "") ?: throw MegaException("Node not found")
            if (event.attr == null) throw MegaException("No attribute found")

            val attr = try {
                MegaUtils.decryptAttr(node.meta.key, event.attr)
            } catch (_: Exception) {
                FileAttr(name = "BAD ATTRIBUTE")
            }

            node.name = attr.name
            node.timestamp = kotlin.time.Instant.fromEpochSeconds(event.ts ?: 0)
        } catch (e: Exception) {
            if (e is MegaException) throw e
            throw MegaException("Failed to process update node event: ${e.message}")
        }
    }

    private suspend fun processDeleteNode(evRaw: JsonElement) {
        try {
            val event = Json.decodeFromJsonElement<FSEvent>(evRaw)
            if (event.n == null) throw MegaException("No node hash found")

            // The lookup+mutate used to be split across two calls: hashLookup()
            // (locked) followed by node.parent.removeChild() and
            // fileSystem.lookup.remove() done unlocked after the lock was
            // already released. Every repair iteration deletes exactly one
            // old node, which the server echoes back as a "d" event straight
            // into this path, so that unlocked write was racing every other
            // coroutine's locked reads/writes of the same map on every single
            // item - a plausible cause of nodes disappearing from the map
            // that were never actually deleted on MEGA. Keep the whole
            // read-then-mutate step under one lock, consistent with
            // addFSNode's locking.
            fileSystem.mutex.withLock {
                val node = fileSystem.lookup[event.n]
                if (node?.parent != null) {
                    node.parent?.removeChild(node)
                    fileSystem.lookup.remove(node.hash)
                }
            }
        } catch (e: Exception) {
            throw MegaException("Failed to process delete node event: ${e.message}")
        }
    }

    private suspend fun newDownload(src: Node): Download {
        // Prepare download message
        val msg = DownloadMsg(
            cmd = "g",
            g = 1,
            n = src.hash,
            ssl = 2
        )

        // Get the node's key
        val key = src.meta.key

        // Send request to get download URL
        val request = Json.encodeToString(arrayOf(msg))
        val result = apiRequest(request)

        // Parse response
        val response = Json.decodeFromString<Array<DownloadResp>>(result)[0]

        // Check for embedded error
        response.err?.let { err ->
            MegaError.parseError(err)?.let { throw it }
        }

        // Decrypt attributes to verify key
        MegaUtils.decryptAttr(key, response.attr)

        // Calculate chunk sizes
        val chunks = MegaUtils.getChunkSizes(response.size.toLong())

        // Adjust download URL for HTTPS if needed
        var downloadUrl = response.g
        if (downloadUrl.startsWith("http://")) {
            downloadUrl = "https://${downloadUrl.removePrefix("http://")}"
        }

        return Download(
            mega = this,
            src = src,
            resourceUrl = downloadUrl,
            chunks = chunks,
            chunkMacs = MutableList(chunks.size) { null }
        )
    }

    private suspend fun newUpload(parent: Node, name: String, fileSize: Long): Upload {
        val uploadMsg = UploadMsg(
            cmd = "u",
            s = fileSize,
            ssl = 2,
        )

        // Send request to get upload URL
        val request = Json.encodeToString(arrayOf(uploadMsg))
        val result = apiRequest(request)

        // Parse response
        val response = Json.decodeFromString<Array<UploadResp>>(result)[0]

        // Generate random encryption key
        val ukey = IntArray(6) { Random.nextInt() }

        // Convert parts of the key to byte arrays for cryptography operations
        val kbytes = MegaUtils.a32ToBytes(ukey.sliceArray(0..3))
        val kiv = MegaUtils.a32ToBytes(intArrayOf(ukey[4], ukey[5], 0, 0))

        // Create IV for encryption
        val iv = MegaUtils.a32ToBytes(intArrayOf(ukey[4], ukey[5], ukey[4], ukey[5]))

        // Calculate chunk sizes for the file
        var chunks = MegaUtils.getChunkSizes(fileSize)

        // For zero-sized files, add a single empty chunk
        if (chunks.isEmpty()) {
            chunks = listOf(ChunkSize(0, 0))
        }

        // Ensure HTTPS if configured
        var uploadUrl = response.p
        if (uploadUrl.startsWith("http://")) {
            uploadUrl = "https://" + uploadUrl.removePrefix("http://")
        }

        // Create and return the Upload object
        return Upload(
            mega = this,
            parentHash = parent.hash,
            name = name,
            uploadUrl = uploadUrl,
            iv = iv,
            kiv = kiv,
            kbytes = kbytes,
            masterKey = masterKey,
            ukey = ukey,
            chunks = chunks,
            chunkMacs = Array(chunks.size) { ByteArray(0) },
            completionHandle = ByteArray(0)
        )
    }

    /**
     * Uploads [thumbnailBytes] (already a small JPEG, no further encoding
     * needed) as MEGA's "thumbnail" file attribute (type 0) and attaches it
     * to [node], making it resident on MEGA itself and fetchable by any
     * client without downloading the original — the same model Google Drive
     * and Synology File Station already use.
     *
     * This is a write path we hadn't exercised before (listing/downloading
     * only); intentionally kept separate from [downloadFile]/[uploadFile] so
     * a failure here never affects the normal transfer paths.
     */
    @OptIn(DelicateCryptographyApi::class)
    suspend fun attachThumbnail(node: Node, thumbnailBytes: ByteArray) {
        // Attribute blobs are AES-128-CBC encrypted (zero IV) with just the
        // first 16 bytes of the file's 32-byte key, zero-padded to a 16-byte
        // boundary. See MEGA's protocol / qgustavor/mega's AES.encryptCBC.
        val fileKey = node.meta.key.copyOfRange(0, 16)
        val cipher = MegaUtils.getAesCBCCipher(fileKey)
        val zeroIv = ByteArray(16)
        val padded = MegaUtils.paddnull(thumbnailBytes, 16)
        val encrypted = cipher.encryptWithIvBlocking(zeroIv, padded)

        // Step 1 ("ufa"): request an upload URL for this attribute's bytes.
        val ufaMsg = UfaMsg(cmd = "ufa", s = encrypted.size.toLong(), ssl = 2)
        val ufaResult = apiRequest(Json.encodeToString(arrayOf(ufaMsg)))
        val ufaResp = Json.decodeFromString<Array<UfaResp>>(ufaResult)[0]
        var uploadUrl = ufaResp.p
        if (uploadUrl.startsWith("http://")) {
            uploadUrl = "https://${uploadUrl.removePrefix("http://")}"
        }

        // Step 2: POST the encrypted bytes. The path suffix is the attribute
        // type index (0 = thumbnail), not a byte offset like regular chunk
        // uploads. The response body is the attribute's handle.
        var handle: ByteArray? = null
        var lastError: Exception? = null
        var sleepTime = minSleepTime
        for (retry in 0..RETRIES) {
            try {
                val response: HttpResponse = httpClient.post("$uploadUrl/0") {
                    setBody(encrypted)
                }
                if (response.status.value == 200) {
                    val body = response.bodyAsBytes()
                    if (body.isEmpty()) throw MegaException("MEGA returned an empty attribute handle")
                    handle = body
                    lastError = null
                    break
                }
                lastError = MegaException("HTTP status: ${response.status.value}")
            } catch (e: Exception) {
                lastError = e
            }
            delay(sleepTime.inWholeMilliseconds)
            sleepTime = (sleepTime.inWholeMilliseconds * 2).coerceAtMost(maxSleepTime.inWholeMilliseconds).toDuration(DurationUnit.MILLISECONDS)
        }
        lastError?.let { throw it }
        val attrHandle = handle ?: throw MegaException("Attribute upload failed: no handle returned")

        // Step 3 ("pfa"): attach the uploaded attribute (by its handle) to
        // the node as its thumbnail ("0*<handle>").
        val pfaMsg = PfaMsg(
            cmd = "pfa",
            n = node.hash,
            fa = "0*${MegaUtils.base64urlEncode(attrHandle)}",
        )
        apiRequest(Json.encodeToString(arrayOf(pfaMsg)))

        // Reflect locally so repeated calls in the same session can skip
        // nodes that already have a thumbnail attached.
        node.fileAttrString = pfaMsg.fa
    }

    /**
     * Fetches and decrypts [node]'s resident thumbnail attribute (type 0),
     * previously written by [attachThumbnail], without downloading the
     * original file. Returns null if [node] has no such attribute.
     *
     * Protocol (confirmed against the official SDK's `fileattributefetch.cpp`
     * / `CommandGetFA` and a third-party Rust client's `download_attribute`):
     *  1. Parse `node.fileAttrString` (e.g. "0*m1PMQ0bOiRI/1*xxx") for the
     *     type-0 entry's handle.
     *  2. "ufa" request keyed by that handle (`fah`, not `s`) → `{"p":"<url>"}`.
     *  3. POST the raw 8 attribute-handle bytes (decoded from the base64url
     *     string) to "<url>/0" (0 = thumbnail type index, same suffix as the
     *     upload side). The response body is NOT just the ciphertext: it's
     *     an 8-byte opaque hash, then a 4-byte little-endian length, then
     *     the AES-128-CBC (zero IV) encrypted attribute bytes themselves.
     *  4. Decrypt with the same zero-IV CBC scheme as the write path, using
     *     the first 16 bytes of the node's own key, and trim to the decoded
     *     length (the ciphertext is block-padded).
     */
    @OptIn(DelicateCryptographyApi::class)
    suspend fun fetchThumbnail(node: Node): ByteArray? {
        val attrString = node.fileAttrString ?: return null
        // Each "/"-separated entry may be prefixed with "<n>:" (an internal
        // sequence number MEGA assigns per attribute addition) before the
        // "<type>*<handle>" part, e.g. "902:0*m1PMQ0bOiRI".
        val handleB64 = attrString.split('/')
            .map { it.substringAfter(':') }
            .firstOrNull { it.startsWith("0*") }
            ?.removePrefix("0*")
            ?: return null

        val ufaMsg = UfaFetchMsg(cmd = "ufa", fah = handleB64, ssl = 2, r = 1, v = 3)
        val ufaResult = apiRequest(Json.encodeToString(arrayOf(ufaMsg)))
        val ufaResp = Json.decodeFromString<Array<UfaResp>>(ufaResult)[0]
        var fetchUrl = ufaResp.p
        if (fetchUrl.startsWith("http://")) {
            fetchUrl = "https://${fetchUrl.removePrefix("http://")}"
        }

        val handleBytes = MegaUtils.base64urlDecode(handleB64)

        var body: ByteArray? = null
        var lastError: Exception? = null
        var sleepTime = minSleepTime
        for (retry in 0..RETRIES) {
            try {
                val response: HttpResponse = httpClient.post("$fetchUrl/0") {
                    setBody(handleBytes)
                }
                if (response.status.value == 200) {
                    body = response.bodyAsBytes()
                    lastError = null
                    break
                }
                lastError = MegaException("HTTP status: ${response.status.value}")
            } catch (e: Exception) {
                lastError = e
            }
            delay(sleepTime.inWholeMilliseconds)
            sleepTime = (sleepTime.inWholeMilliseconds * 2).coerceAtMost(maxSleepTime.inWholeMilliseconds).toDuration(DurationUnit.MILLISECONDS)
        }
        lastError?.let { throw it }
        val raw = body ?: return null

        // 8-byte hash + 4-byte little-endian length header precede the
        // encrypted payload (matches the real SDK's fetch response layout).
        if (raw.size < 12) throw MegaException("MEGA attribute response too short (${raw.size} bytes)")
        val declaredLen = (raw[8].toInt() and 0xFF) or
            ((raw[9].toInt() and 0xFF) shl 8) or
            ((raw[10].toInt() and 0xFF) shl 16) or
            ((raw[11].toInt() and 0xFF) shl 24)
        val encrypted = raw.copyOfRange(12, raw.size)

        val fileKey = node.meta.key.copyOfRange(0, 16)
        val cipher = MegaUtils.getAesCBCCipher(fileKey)
        val zeroIv = ByteArray(16)
        val decrypted = cipher.decryptWithIvBlocking(zeroIv, encrypted)
        return decrypted.copyOfRange(0, declaredLen.coerceAtMost(decrypted.size))
    }
}
