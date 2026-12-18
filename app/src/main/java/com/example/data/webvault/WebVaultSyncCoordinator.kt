package com.example.data.webvault

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.example.BuildConfig
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultEntityMapper
import com.example.data.storage.db.WebVaultSyncJobDao
import com.example.data.storage.db.WebVaultSyncJobEntity
import com.example.data.storage.impl.EncryptionServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.TrashSyncListener
import com.example.data.vault.video.ChunkedVideoCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.UUID

object RecentlyDeletedRetention {
    const val RETENTION_DAYS = 30
    const val DAY_MS = 24L * 60L * 60L * 1000L
    const val RETENTION_WINDOW_MS = RETENTION_DAYS * DAY_MS

    fun daysLeft(deletedAtMs: Long, nowMs: Long = System.currentTimeMillis()): Int {
        val elapsed = (nowMs - deletedAtMs).coerceAtLeast(0L)
        val remaining = RETENTION_WINDOW_MS - elapsed
        if (remaining <= 0L) return 0
        return ((remaining + DAY_MS - 1L) / DAY_MS).toInt().coerceIn(1, RETENTION_DAYS)
    }

    fun isExpired(deletedAtMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
        return (nowMs - deletedAtMs) >= RETENTION_WINDOW_MS
    }

    fun formatDaysLeftLabel(deletedAtMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val days = daysLeft(deletedAtMs, nowMs)
        return if (days == 1) "1 day left" else "$days days left"
    }
}

enum class SyncOperation {
    UPLOAD,
    DELETE,
    RESTORE,
    PURGE
}

enum class SyncJobStatus {
    PENDING,
    IN_PROGRESS,
    WAITING_SERVER_UPDATE,
    FAILED,
    COMPLETED,
    DRIVE_TRASHED,
    PERMANENT_ERROR
}

data class WebVaultSyncUiState(
    val hasApiKey: Boolean = false,
    val isConnected: Boolean = false,
    val connectedEmail: String? = null,
    val isSyncing: Boolean = false,
    val isPausedForDriveReconnect: Boolean = false,
    val lastSyncEpochMs: Long? = null,
    val pendingCount: Int = 0,
    val pendingUploadCount: Int = 0,
    val waitingServerUpdateCount: Int = 0,
    val lastError: String? = null
)

/**
 * Streams a v2 chunked video file one plaintext chunk at a time without loading the whole file in RAM.
 * Every decrypted chunk buffer is zeroed immediately upon consumption or close().
 */
private class V2ChunkedDecryptInputStream(
    file: File,
    private val header: ChunkedVideoCrypto.ChunkedVideoHeader,
    private val itemId: String,
    private val encryptionService: EncryptionService
) : InputStream() {
    private val raf = RandomAccessFile(file, "r")
    private var chunkIndex = 0
    private var currentChunk: ByteArray? = null
    private var currentOffset = 0
    private var closed = false

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) throw IOException("Stream closed")
        if (len == 0) return 0
        val chunk = ensureCurrentChunk() ?: return -1
        val available = chunk.size - currentOffset
        val toCopy = minOf(len, available)
        System.arraycopy(chunk, currentOffset, b, off, toCopy)
        currentOffset += toCopy
        if (currentOffset >= chunk.size) {
            wipeCurrentChunk()
        }
        return toCopy
    }

    private fun ensureCurrentChunk(): ByteArray? {
        val existing = currentChunk
        if (existing != null && currentOffset < existing.size) {
            return existing
        }
        wipeCurrentChunk()
        if (chunkIndex >= header.chunkCount) {
            return null
        }
        val nextChunk = runBlocking {
            ChunkedVideoCrypto.readAndDecryptChunk(
                raf = raf,
                header = header,
                fileId = itemId,
                chunkIndex = chunkIndex,
                encryptionService = encryptionService
            )
        }.getOrElse { err ->
            throw IOException("Failed streaming v2 chunk $chunkIndex decryption", err)
        }
        chunkIndex++
        currentChunk = nextChunk
        currentOffset = 0
        return nextChunk
    }

    private fun wipeCurrentChunk() {
        currentChunk?.fill(0)
        currentChunk = null
        currentOffset = 0
    }

    override fun close() {
        if (!closed) {
            closed = true
            wipeCurrentChunk()
            runCatching { raf.close() }
        }
    }
}

/**
 * ByteArray InputStream wrapper that zeroes consumed slices immediately and the full buffer on close().
 */
private class ZeroingByteArrayInputStream(
    private val buffer: ByteArray
) : InputStream() {
    private var pos = 0
    private var closed = false

    override fun read(): Int {
        if (closed) throw IOException("Stream closed")
        if (pos >= buffer.size) return -1
        val value = buffer[pos].toInt() and 0xFF
        buffer[pos] = 0
        pos++
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) throw IOException("Stream closed")
        if (len == 0) return 0
        if (pos >= buffer.size) return -1
        val toCopy = minOf(len, buffer.size - pos)
        System.arraycopy(buffer, pos, b, off, toCopy)
        buffer.fill(0, pos, pos + toCopy)
        pos += toCopy
        return toCopy
    }

    override fun close() {
        if (!closed) {
            closed = true
            buffer.fill(0)
        }
    }
}

class WebVaultSyncCoordinator(
    private val context: Context,
    private val store: WebVaultSyncStore = WebVaultSyncStore(context),
    private val authClient: WebVaultAuthClient = HttpWebVaultAuthClient(),
    private val api: WebVaultApi = HttpWebVaultApi(),
    private val syncJobDao: WebVaultSyncJobDao = VaultDatabase.liveWebVaultSyncJobDao(context),
    private val metadataService: MetadataService = MetadataServiceImpl(VaultDatabase.liveVaultDao(context)),
    private val storageService: StorageService = StorageServiceImpl(context),
    val encryptionService: EncryptionService = EncryptionServiceImpl(),
    private val apiKeyProvider: () -> String = { BuildConfig.WEB_FIREBASE_API_KEY },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val isOnline: () -> Boolean = { defaultIsOnline(context) },
    private val stagingDir: File = File(context.noBackupFilesDir, "webvault_staging"),
    private val backoffBaseMs: Long = DEFAULT_BACKOFF_BASE_MS,
    private val backoffMaxMs: Long = DEFAULT_BACKOFF_MAX_MS
) {
    companion object {
        private const val LOG_TAG = "WebVaultSync"
        const val WAITING_SERVER_UPDATE_MESSAGE = "waiting for website update"
        const val DRIVE_RECONNECT_MESSAGE = "Google Drive needs reconnecting on the website"
        const val CANT_RESTORE_MESSAGE = "Can't restore: file is gone from Drive"
        const val DEFAULT_BACKOFF_BASE_MS = 5_000L
        const val DEFAULT_BACKOFF_MAX_MS = 300_000L
        private const val MAX_INDEX_CONFLICT_RETRIES = 3

        @Volatile
        private var INSTANCE: WebVaultSyncCoordinator? = null

        fun getInstance(context: Context): WebVaultSyncCoordinator {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: WebVaultSyncCoordinator(context.applicationContext).also { created ->
                    created.registerNetworkObserver()
                    created.triggerStartupSyncIfReady()
                    INSTANCE = created
                }
            }
        }

        private fun defaultIsOnline(context: Context): Boolean {
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val network = cm.activeNetwork ?: return false
                    val caps = cm.getNetworkCapabilities(network) ?: return false
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                } else {
                    @Suppress("DEPRECATION")
                    cm.activeNetworkInfo?.isConnected == true
                }
            } catch (_: Exception) {
                true
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val tokenMutex = Mutex()
    @Volatile
    private var retryJob: Job? = null

    @Volatile
    private var cachedIdToken: String? = null

    @Volatile
    private var idTokenExpiresAtMs: Long = 0L

    private val _isConnectedFlow = MutableStateFlow(store.isConnected())
    private val _connectedEmailFlow = MutableStateFlow(store.getConnectedEmail())
    private val _isSyncingFlow = MutableStateFlow(false)
    private val _driveReconnectRequiredFlow = MutableStateFlow(store.isDriveReconnectRequired())
    private val _lastSyncFlow = MutableStateFlow(store.getLastSyncEpochMs())
    private val _lastErrorFlow = MutableStateFlow(store.getLastError())
    private val _uiState = MutableStateFlow(
        WebVaultSyncUiState(
            hasApiKey = apiKeyProvider().isNotBlank(),
            isConnected = _isConnectedFlow.value,
            connectedEmail = _connectedEmailFlow.value,
            isSyncing = false,
            isPausedForDriveReconnect = _driveReconnectRequiredFlow.value,
            lastSyncEpochMs = _lastSyncFlow.value,
            pendingCount = 0,
            pendingUploadCount = 0,
            waitingServerUpdateCount = 0,
            lastError = _lastErrorFlow.value
        )
    )
    val uiState: StateFlow<WebVaultSyncUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            combine(
                listOf(
                    _isConnectedFlow,
                    _connectedEmailFlow,
                    _isSyncingFlow,
                    _driveReconnectRequiredFlow,
                    _lastSyncFlow,
                    _lastErrorFlow,
                    syncJobDao.observePendingCount(),
                    syncJobDao.observePendingUploadCount(),
                    syncJobDao.observeWaitingServerUpdateCount()
                )
            ) { values ->
                val connected = values[0] as Boolean
                val email = values[1] as String?
                val syncing = values[2] as Boolean
                val pausedDrive = values[3] as Boolean
                val lastSync = values[4] as Long?
                val lastErr = values[5] as String?
                val pending = values[6] as Int
                val pendingUploads = values[7] as Int
                val waiting = values[8] as Int
                WebVaultSyncUiState(
                    hasApiKey = apiKeyProvider().isNotBlank(),
                    isConnected = connected,
                    connectedEmail = email,
                    isSyncing = syncing,
                    isPausedForDriveReconnect = pausedDrive,
                    lastSyncEpochMs = lastSync,
                    pendingCount = pending,
                    pendingUploadCount = pendingUploads,
                    waitingServerUpdateCount = waiting,
                    lastError = lastErr
                )
            }.collect { state ->
                runCatching {
                    _uiState.value = state
                }
            }
        }
    }

    internal fun shutdownForTesting() {
        retryJob?.cancel()
        retryJob = null
        scope.coroutineContext[Job]?.cancel()
    }

    fun computeBackoffMs(attempts: Int): Long {
        if (attempts <= 0 || backoffBaseMs <= 0L) return 0L
        val shift = (attempts - 1).coerceAtMost(10)
        val raw = backoffBaseMs * (1L shl shift)
        return raw.coerceAtMost(backoffMaxMs.coerceAtLeast(backoffBaseMs))
    }

    fun registerNetworkObserver() {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        onNetworkAvailable()
                    }
                })
            }
        } catch (_: Exception) {
        }
    }

    internal fun onNetworkAvailable() {
        if (store.isConnected() && !store.isDriveReconnectRequired()) {
            triggerSyncAsync(forceImmediate = true)
        }
    }

    fun triggerStartupSyncIfReady() {
        if (store.isConnected() && !store.isDriveReconnectRequired() && isOnline()) {
            triggerSyncAsync(forceImmediate = false)
        }
    }

    fun refreshUiFlags() {
        val connected = store.isConnected()
        val email = if (connected) store.getConnectedEmail() else null
        val pausedDrive = if (connected) store.isDriveReconnectRequired() else false
        _isConnectedFlow.value = connected
        _connectedEmailFlow.value = email
        _driveReconnectRequiredFlow.value = pausedDrive
        _lastSyncFlow.value = store.getLastSyncEpochMs()
        _lastErrorFlow.value = store.getLastError()
        _uiState.value = _uiState.value.copy(
            hasApiKey = apiKeyProvider().isNotBlank(),
            isConnected = connected,
            connectedEmail = email,
            isPausedForDriveReconnect = pausedDrive,
            lastSyncEpochMs = _lastSyncFlow.value,
            lastError = _lastErrorFlow.value
        )
    }

    suspend fun connect(
        email: String,
        passwordChars: CharArray,
        passphraseChars: CharArray
    ): Result<Unit> {
        var masterKey: ByteArray? = null
        val trimmedEmail = email.trim()
        val apiKey = apiKeyProvider().trim()
        val runtimeSecrets = mutableListOf<String>()
        if (apiKey.isNotBlank()) runtimeSecrets.add(apiKey)
        val runtimeSecretChars = listOf(passwordChars, passphraseChars)

        return try {
            if (apiKey.isBlank()) {
                return Result.failure(IllegalStateException("Add WEB_FIREBASE_API_KEY in AI Studio Secrets"))
            }
            if (trimmedEmail.isBlank() || passwordChars.isEmpty() || passphraseChars.isEmpty()) {
                return Result.failure(IllegalArgumentException("Email, password, and vault passphrase are required"))
            }

            val authResult = authClient.signInWithPassword(apiKey, trimmedEmail, passwordChars)
                .getOrElse { err ->
                    val clean = WebVaultSecretSanitizer.sanitizeThrowable(
                        err,
                        runtimeSecrets,
                        "Sign-in failed",
                        runtimeSecretChars
                    )
                    recordGlobalError(clean.message ?: "Sign-in failed", runtimeSecrets, runtimeSecretChars)
                    return Result.failure(clean)
                }
            runtimeSecrets.add(authResult.idToken)
            runtimeSecrets.add(authResult.refreshToken)

            val metaJson = api.getMeta(authResult.idToken)
                .getOrElse { err ->
                    val clean = WebVaultSecretSanitizer.sanitizeThrowable(
                        err,
                        runtimeSecrets,
                        "Failed fetching vault metadata",
                        runtimeSecretChars
                    )
                    recordGlobalError(clean.message ?: "Failed fetching vault metadata", runtimeSecrets, runtimeSecretChars)
                    return Result.failure(clean)
                }

            masterKey = WebVaultFormat.unwrapMasterKeyWithPassphrase(metaJson, passphraseChars)
            runtimeSecrets.add(WebVaultBase64.encode(masterKey))
            store.saveCredentials(authResult.refreshToken, masterKey, trimmedEmail)

            tokenMutex.withLock {
                cachedIdToken = authResult.idToken
                idTokenExpiresAtMs = clock() + (authResult.expiresInSeconds * 1000L)
            }
            store.setLastError(null)
            _isConnectedFlow.value = true
            _connectedEmailFlow.value = trimmedEmail
            _driveReconnectRequiredFlow.value = false
            _lastErrorFlow.value = null
            enqueueMissingActiveUploads()
            val connectStatus = if (isOnline()) api.getStatus(authResult.idToken).getOrNull() else null
            if (connectStatus != null) {
                if (!connectStatus.google) {
                    pauseForDriveReconnectLocked(runtimeSecrets)
                } else if (connectStatus.trash) {
                    enqueueDeferredDeletesIfNeeded(authResult.idToken, masterKey)
                }
            }
            if (isOnline() && syncJobDao.getActiveJobsSync().isNotEmpty()) {
                triggerSyncAsync(forceImmediate = true)
            }
            Result.success(Unit)
        } catch (e: Exception) {
            val sanitized = WebVaultSecretSanitizer.sanitizeThrowable(
                e,
                runtimeSecrets,
                "Website Drive sync connection failed",
                runtimeSecretChars
            )
            recordGlobalError(
                sanitized.message ?: "Website Drive sync connection failed",
                runtimeSecrets,
                runtimeSecretChars
            )
            Result.failure(sanitized)
        } finally {
            passwordChars.fill('\u0000')
            passphraseChars.fill('\u0000')
            masterKey?.fill(0)
            runtimeSecrets.clear()
        }
    }

    suspend fun disconnect() {
        retryJob?.cancel()
        retryJob = null
        syncMutex.withLock {
            retryJob?.cancel()
            retryJob = null
            tokenMutex.withLock {
                cachedIdToken = null
                idTokenExpiresAtMs = 0L
            }
            store.clearAllAndDeleteKey()
            syncJobDao.clearAllJobs()
            cleanupStagingFiles()
            _isConnectedFlow.value = false
            _connectedEmailFlow.value = null
            _driveReconnectRequiredFlow.value = false
            _lastSyncFlow.value = null
            _lastErrorFlow.value = null
        }
    }

    fun triggerSyncAsync(forceImmediate: Boolean = false) {
        scope.launch {
            runPendingSync(forceImmediate = forceImmediate)
        }
    }

    fun asTrashSyncListener(): TrashSyncListener = object : TrashSyncListener {
        override suspend fun onMovedToTrash(itemId: String) {
            enqueueTrash(itemId)
        }

        override suspend fun onRestoredFromTrash(itemId: String) {
            enqueueRestore(itemId)
        }

        override suspend fun onPermanentlyDeleted(itemId: String, driveFileId: String?) {
            enqueuePurge(itemId, driveFileId)
        }
    }

    suspend fun enqueueUpload(itemId: String) {
        if (!store.isConnected()) return
        val item = metadataService.getMetadata(itemId).getOrNull() ?: return
        if (item.isVersionSnapshot || item.status != VaultItemStatus.ACTIVE) return
        val now = clock()
        syncJobDao.upsertJob(
            WebVaultSyncJobEntity(
                id = UUID.randomUUID().toString(),
                itemId = itemId,
                driveFileId = item.driveFileId,
                operation = SyncOperation.UPLOAD.name,
                status = SyncJobStatus.PENDING.name,
                indexUpdated = 0,
                attempts = 0,
                lastError = null,
                createdAt = now,
                updatedAt = now
            )
        )
        if (isOnline()) {
            triggerSyncAsync()
        }
    }

    suspend fun enqueueTrash(itemId: String) {
        if (!store.isConnected()) return
        val item = metadataService.getMetadata(itemId).getOrNull()
        val now = clock()
        syncJobDao.upsertJob(
            WebVaultSyncJobEntity(
                id = UUID.randomUUID().toString(),
                itemId = itemId,
                driveFileId = item?.driveFileId,
                operation = SyncOperation.DELETE.name,
                status = SyncJobStatus.PENDING.name,
                indexUpdated = 0,
                attempts = 0,
                lastError = null,
                createdAt = now,
                updatedAt = now
            )
        )
        if (isOnline()) {
            triggerSyncAsync()
        }
    }

    suspend fun enqueueRestore(itemId: String) {
        if (!store.isConnected()) return
        val item = metadataService.getMetadata(itemId).getOrNull()
        if (item != null && item.driveTrashed) {
            runCatching { metadataService.updateMetadata(itemId) { it.copy(driveTrashed = false) } }
        }
        clearTrackedMarkersForItem(itemId, item?.driveFileId)
        val now = clock()
        syncJobDao.upsertJob(
            WebVaultSyncJobEntity(
                id = UUID.randomUUID().toString(),
                itemId = itemId,
                driveFileId = item?.driveFileId,
                operation = SyncOperation.RESTORE.name,
                status = SyncJobStatus.PENDING.name,
                indexUpdated = 0,
                attempts = 0,
                lastError = null,
                createdAt = now,
                updatedAt = now
            )
        )
        if (isOnline()) {
            triggerSyncAsync()
        }
    }

    suspend fun enqueuePurge(itemId: String, driveFileIdHint: String? = null) {
        if (!store.isConnected()) return
        val item = metadataService.getMetadata(itemId).getOrNull()
        val existingJobs = syncJobDao.getJobsForItemSync(itemId)
        val resolvedDriveId = driveFileIdHint?.takeIf { it.isNotBlank() }
            ?: item?.driveFileId
            ?: existingJobs.lastOrNull { !it.driveFileId.isNullOrBlank() }?.driveFileId

        // Cancel pending local-only UPLOAD/DELETE/RESTORE jobs and any completed marker before queueing PURGE
        existingJobs.filter { it.status != SyncJobStatus.COMPLETED.name }.forEach { oldJob ->
            if (oldJob.operation != SyncOperation.PURGE.name) {
                syncJobDao.deleteJobById(oldJob.id)
            }
        }

        if (resolvedDriveId.isNullOrBlank()) {
            return
        }

        val now = clock()
        syncJobDao.upsertJob(
            WebVaultSyncJobEntity(
                id = UUID.randomUUID().toString(),
                itemId = itemId,
                driveFileId = resolvedDriveId,
                operation = SyncOperation.PURGE.name,
                status = SyncJobStatus.PENDING.name,
                indexUpdated = 0,
                attempts = 0,
                lastError = null,
                createdAt = now,
                updatedAt = now
            )
        )
        if (isOnline()) {
            triggerSyncAsync()
        }
    }

    suspend fun runPendingSync(forceImmediate: Boolean = false): Result<Unit> {
        if (!store.isConnected()) return Result.success(Unit)
        if (apiKeyProvider().isBlank()) return Result.success(Unit)
        if (!forceImmediate && store.isDriveReconnectRequired()) return Result.success(Unit)
        if (!isOnline()) return Result.success(Unit)

        return syncMutex.withLock {
            if (!forceImmediate && store.isDriveReconnectRequired()) {
                return@withLock Result.success(Unit)
            }
            retryJob?.cancel()
            retryJob = null
            _isSyncingFlow.value = true
            cleanupStagingFiles()
            var masterKey: ByteArray? = null
            val runtimeSecrets = mutableListOf<String>()
            apiKeyProvider().trim().takeIf { it.isNotBlank() }?.let { runtimeSecrets.add(it) }
            store.getRefreshToken()?.let { runtimeSecrets.add(it) }

            try {
                masterKey = store.getMasterKey()
                    ?: return@withLock Result.failure(IllegalStateException("Missing encrypted master key"))
                runtimeSecrets.add(WebVaultBase64.encode(masterKey))

                val idToken = getValidIdToken().getOrElse { err ->
                    val clean = WebVaultSecretSanitizer.sanitizeThrowable(err, runtimeSecrets, "Auth refresh failed")
                    recordGlobalError(clean.message ?: "Auth refresh failed", runtimeSecrets)
                    return@withLock Result.failure(clean)
                }
                runtimeSecrets.add(idToken)

                // Check server capabilities & Google Drive connection status
                val serverStatus = api.getStatus(idToken).getOrElse { err ->
                    if (isGoogleNotConnectedError(err)) {
                        pauseForDriveReconnectLocked(runtimeSecrets)
                        return@withLock Result.failure(WebVaultApiException(409, "google_not_connected", "GET /api/status"))
                    }
                    val clean = WebVaultSecretSanitizer.sanitizeThrowable(err, runtimeSecrets, "Status check failed")
                    recordGlobalError(clean.message ?: "Status check failed", runtimeSecrets)
                    return@withLock Result.failure(clean)
                }
                if (!serverStatus.google) {
                    pauseForDriveReconnectLocked(runtimeSecrets)
                    return@withLock Result.failure(WebVaultApiException(409, "google_not_connected", "GET /api/status"))
                }
                if (store.isDriveReconnectRequired()) {
                    store.setDriveReconnectRequired(false)
                    _driveReconnectRequiredFlow.value = false
                }

                // 1. Enforce 30-day automatic expiry locally & remotely
                enforceExpiredRetention(idToken, masterKey)

                // 2. When trash is supported on server, queue one-time deferred deletes for prior deleted items
                if (serverStatus.trash) {
                    enqueueDeferredDeletesIfNeeded(idToken, masterKey)
                }

                // 3. Process queued sync jobs respecting backoff windows unless forced manually or on network return
                val jobs = syncJobDao.getActiveJobsSync()
                val passNow = clock()
                var hadFailure: Throwable? = null
                var hadWaitingUpdate = false
                var pausedGoogleNotConnected = false
                var hadCantRestoreError = false
                var permanentErrorCode: String? = null
                var skippedForBackoff = 0
                var shortestRetryDelayMs = Long.MAX_VALUE

                for (job in jobs) {
                    if (!forceImmediate && job.status == SyncJobStatus.FAILED.name && job.attempts > 0) {
                        val backoffMs = computeBackoffMs(job.attempts)
                        val readyAt = job.updatedAt + backoffMs
                        if (passNow < readyAt) {
                            skippedForBackoff++
                            val remaining = (readyAt - passNow).coerceAtLeast(1L)
                            shortestRetryDelayMs = minOf(shortestRetryDelayMs, remaining)
                            continue
                        }
                    }

                    val outcome = executeJob(job, idToken, masterKey, serverStatus, runtimeSecrets)
                    if (outcome.pausedDriveReconnect) {
                        pausedGoogleNotConnected = true
                        break
                    }
                    if (outcome.waitingServerUpdate) {
                        hadWaitingUpdate = true
                    }
                    if (outcome.cantRestoreError) {
                        hadCantRestoreError = true
                    }
                    if (outcome.permanentErrorCode != null) {
                        permanentErrorCode = outcome.permanentErrorCode
                    }
                    if (outcome.error != null) {
                        hadFailure = outcome.error
                        val nextBackoff = computeBackoffMs(job.attempts + 1)
                        if (nextBackoff > 0L) {
                            shortestRetryDelayMs = minOf(shortestRetryDelayMs, nextBackoff)
                        }
                    }
                }

                syncJobDao.deleteCompletedJobs()

                if (pausedGoogleNotConnected) {
                    pauseForDriveReconnectLocked(runtimeSecrets)
                    return@withLock Result.failure(WebVaultApiException(409, "google_not_connected", "sync"))
                }

                val finishNow = clock()
                val hasActiveCantRestoreMarker = syncJobDao.getAllJobsSync().any {
                    it.status == SyncJobStatus.PERMANENT_ERROR.name && it.lastError == CANT_RESTORE_MESSAGE
                }
                val noticeMsg = when {
                    hadWaitingUpdate -> WAITING_SERVER_UPDATE_MESSAGE
                    hadCantRestoreError -> CANT_RESTORE_MESSAGE
                    permanentErrorCode != null -> "Permanent sync error: $permanentErrorCode"
                    jobs.isEmpty() && _lastErrorFlow.value == CANT_RESTORE_MESSAGE && hasActiveCantRestoreMarker ->
                        CANT_RESTORE_MESSAGE
                    else -> null
                }

                if (hadFailure == null && skippedForBackoff == 0) {
                    store.setLastSyncEpochMs(finishNow)
                    _lastSyncFlow.value = finishNow
                    recordGlobalError(noticeMsg, runtimeSecrets)
                    Result.success(Unit)
                } else if (hadFailure == null) {
                    scheduleRetryLocked(shortestRetryDelayMs)
                    if (noticeMsg != null) {
                        recordGlobalError(noticeMsg, runtimeSecrets)
                    }
                    Result.success(Unit)
                } else {
                    scheduleRetryLocked(shortestRetryDelayMs)
                    recordGlobalError(noticeMsg ?: hadFailure.message, runtimeSecrets)
                    Result.failure(hadFailure)
                }
            } catch (e: Exception) {
                if (isGoogleNotConnectedError(e)) {
                    pauseForDriveReconnectLocked(runtimeSecrets)
                    Result.failure(WebVaultApiException(409, "google_not_connected", "sync"))
                } else {
                    val sanitized = WebVaultSecretSanitizer.sanitizeThrowable(e, runtimeSecrets, "Sync failed")
                    recordGlobalError(sanitized.message ?: "Sync failed", runtimeSecrets)
                    Result.failure(sanitized)
                }
            } finally {
                masterKey?.fill(0)
                runtimeSecrets.clear()
                _isSyncingFlow.value = false
            }
        }
    }

    private fun pauseForDriveReconnectLocked(runtimeSecrets: List<String>) {
        retryJob?.cancel()
        retryJob = null
        store.setDriveReconnectRequired(true)
        _driveReconnectRequiredFlow.value = true
        recordGlobalError(DRIVE_RECONNECT_MESSAGE, runtimeSecrets)
    }

    private fun isGoogleNotConnectedError(throwable: Throwable?): Boolean {
        val apiEx = throwable as? WebVaultApiException ?: return false
        return apiEx.errorCode == "google_not_connected"
    }

    private fun scheduleRetryLocked(delayMs: Long) {
        if (delayMs == Long.MAX_VALUE || delayMs <= 0L || !store.isConnected() || store.isDriveReconnectRequired()) {
            return
        }
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(delayMs)
            if (store.isConnected() && !store.isDriveReconnectRequired() && isOnline()) {
                runPendingSync(forceImmediate = false)
            }
        }
    }

    private fun cleanupStagingFiles() {
        runCatching {
            if (!stagingDir.exists()) return
            stagingDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".ahf1")) {
                    file.delete()
                }
            }
        }
    }

    private data class JobOutcome(
        val waitingServerUpdate: Boolean = false,
        val pausedDriveReconnect: Boolean = false,
        val cantRestoreError: Boolean = false,
        val permanentErrorCode: String? = null,
        val error: Throwable? = null
    )

    private suspend fun executeJob(
        initialJob: WebVaultSyncJobEntity,
        idToken: String,
        masterKey: ByteArray,
        serverStatus: WebVaultStatusResponse,
        runtimeSecrets: MutableList<String>
    ): JobOutcome {
        val now = clock()
        val job = initialJob.copy(
            status = SyncJobStatus.IN_PROGRESS.name,
            attempts = initialJob.attempts + 1,
            updatedAt = now
        )
        syncJobDao.upsertJob(job)

        return try {
            when (SyncOperation.valueOf(job.operation)) {
                SyncOperation.UPLOAD -> executeUpload(job, idToken, masterKey, runtimeSecrets)
                SyncOperation.DELETE -> executeDelete(job, idToken, masterKey, serverStatus)
                SyncOperation.RESTORE -> executeRestore(job, idToken, masterKey)
                SyncOperation.PURGE -> executePurge(job, idToken, masterKey)
            }
        } catch (e: Exception) {
            if (isGoogleNotConnectedError(e)) {
                syncJobDao.upsertJob(
                    initialJob.copy(
                        status = SyncJobStatus.PENDING.name,
                        lastError = null,
                        updatedAt = initialJob.updatedAt
                    )
                )
                return JobOutcome(pausedDriveReconnect = true)
            }
            val apiErr = e as? WebVaultApiException
            if (apiErr != null && apiErr.isPermanentClientError) {
                val code = apiErr.errorCode ?: "bad_id"
                android.util.Log.w(LOG_TAG, "Permanent sync error: $code")
                syncJobDao.upsertJob(
                    job.copy(
                        status = SyncJobStatus.PERMANENT_ERROR.name,
                        lastError = code,
                        updatedAt = clock()
                    )
                )
                return JobOutcome(permanentErrorCode = code)
            }
            val sanitized = WebVaultSecretSanitizer.sanitizeThrowable(e, runtimeSecrets, "Sync job failed")
            syncJobDao.upsertJob(
                job.copy(
                    status = SyncJobStatus.FAILED.name,
                    lastError = sanitized.message,
                    updatedAt = clock()
                )
            )
            JobOutcome(error = sanitized)
        }
    }

    private suspend fun executeUpload(
        job: WebVaultSyncJobEntity,
        idToken: String,
        masterKey: ByteArray,
        runtimeSecrets: MutableList<String>
    ): JobOutcome {
        val metaImpl = metadataService as? MetadataServiceImpl
        val payload = metaImpl?.getPayload(job.itemId)?.getOrNull()
        val item = payload?.metadata ?: metadataService.getMetadata(job.itemId).getOrNull()

        if (item == null || item.isVersionSnapshot || item.status != VaultItemStatus.ACTIVE) {
            syncJobDao.upsertJob(job.copy(status = SyncJobStatus.COMPLETED.name, updatedAt = clock()))
            return JobOutcome()
        }

        if (!stagingDir.exists()) stagingDir.mkdirs()
        val stagedFile = File(stagingDir, "${item.id}_${UUID.randomUUID()}.ahf1")
        val fileKey = WebVaultFormat.generateRandomKey()
        runtimeSecrets.add(WebVaultBase64.encode(fileKey))

        return try {
            val stats: EncryptedFileStats = openPlaintextInputStream(item.id).getOrElse {
                throw IOException("Failed opening local encrypted payload for upload")
            }.use { plainStream ->
                FileOutputStream(stagedFile).use { outStream ->
                    WebVaultFormat.encryptFileStream(plainStream, outStream, fileKey)
                }
            }

            val uploadReq = api.requestUploadUrl(idToken, stagedFile.length())
                .getOrElse { throw it }

            val uploadedId = api.uploadEncryptedFile(idToken, uploadReq.url, stagedFile)
                .getOrElse { throw it }

            val mimeType = inferMimeType(payload)
            val fileName = item.displayName.ifBlank { item.title }
            val entry = WebVaultIndexEntry(
                id = uploadedId,
                name = fileName,
                type = mimeType,
                size = stats.plaintextBytes,
                added = WebVaultFormat.formatIsoUtcEpochMs(clock()),
                keyB64 = WebVaultBase64.encode(fileKey)
            )

            updateRemoteIndexWithRetry(idToken, masterKey) { currentIndex ->
                WebVaultIndexMerge.mergeEntry(currentIndex, entry, overwriteExisting = true)
            }.getOrElse { throw it }

            metadataService.updateMetadata(item.id) { current ->
                current.copy(driveFileId = uploadedId)
            }

            syncJobDao.upsertJob(
                job.copy(
                    driveFileId = uploadedId,
                    status = SyncJobStatus.COMPLETED.name,
                    indexUpdated = 1,
                    lastError = null,
                    updatedAt = clock()
                )
            )
            JobOutcome()
        } finally {
            fileKey.fill(0)
            runCatching { stagedFile.delete() }
        }
    }

    private suspend fun executeDelete(
        initialJob: WebVaultSyncJobEntity,
        idToken: String,
        masterKey: ByteArray,
        serverStatus: WebVaultStatusResponse
    ): JobOutcome {
        var job = initialJob
        val item = metadataService.getMetadata(job.itemId).getOrNull()
        val driveFileId = job.driveFileId?.takeIf { it.isNotBlank() }
            ?: item?.driveFileId?.takeIf { it.isNotBlank() }

        if (driveFileId == null) {
            syncJobDao.upsertJob(job.copy(status = SyncJobStatus.COMPLETED.name, updatedAt = clock()))
            return JobOutcome()
        }

        if (job.indexUpdated == 0) {
            val deletedIso = WebVaultFormat.formatIsoUtcEpochMs(item?.deletedAt ?: job.createdAt)
            updateRemoteIndexWithRetry(idToken, masterKey) { index ->
                var modified = false
                val updatedFiles = index.files.map { entry ->
                    if (entry.id == driveFileId) {
                        modified = true
                        entry.withDeleted(deletedIso)
                    } else {
                        entry
                    }
                }
                if (modified) index.copy(files = updatedFiles) else index
            }.getOrElse { throw it }

            job = job.copy(driveFileId = driveFileId, indexUpdated = 1, updatedAt = clock())
            syncJobDao.upsertJob(job)
        }

        if (!serverStatus.trash) {
            // Server does not support trash yet: keep "deleted" in index.bin and leave Drive file untouched
            syncJobDao.upsertJob(
                job.copy(
                    status = SyncJobStatus.COMPLETED.name,
                    lastError = null,
                    updatedAt = clock()
                )
            )
            return JobOutcome()
        }

        return when (api.deleteFile(idToken, driveFileId).getOrElse { throw it }) {
            RemoteTrashActionResult.Success,
            RemoteTrashActionResult.NotFound404,
            RemoteTrashActionResult.Gone404 -> {
                if (item != null && !item.driveTrashed) {
                    runCatching { metadataService.updateMetadata(item.id) { it.copy(driveTrashed = true) } }
                }
                syncJobDao.upsertJob(
                    job.copy(
                        driveFileId = driveFileId,
                        status = SyncJobStatus.DRIVE_TRASHED.name,
                        lastError = null,
                        updatedAt = clock()
                    )
                )
                JobOutcome()
            }
        }
    }

    private suspend fun executeRestore(
        initialJob: WebVaultSyncJobEntity,
        idToken: String,
        masterKey: ByteArray
    ): JobOutcome {
        var job = initialJob
        val item = metadataService.getMetadata(job.itemId).getOrNull()
        val driveFileId = job.driveFileId?.takeIf { it.isNotBlank() }
            ?: item?.driveFileId?.takeIf { it.isNotBlank() }

        if (item != null && item.driveTrashed) {
            runCatching { metadataService.updateMetadata(item.id) { it.copy(driveTrashed = false) } }
        }
        clearTrackedMarkersForItem(job.itemId, driveFileId, excludeJobId = job.id)

        if (driveFileId == null) {
            syncJobDao.upsertJob(job.copy(status = SyncJobStatus.COMPLETED.name, updatedAt = clock()))
            return JobOutcome()
        }

        if (job.indexUpdated == 0) {
            updateRemoteIndexWithRetry(idToken, masterKey) { index ->
                var modified = false
                val updatedFiles = index.files.map { entry ->
                    if (entry.id == driveFileId) {
                        modified = true
                        entry.withDeleted(null)
                    } else {
                        entry
                    }
                }
                if (modified) index.copy(files = updatedFiles) else index
            }.getOrElse { throw it }

            job = job.copy(driveFileId = driveFileId, indexUpdated = 1, updatedAt = clock())
            syncJobDao.upsertJob(job)
        }

        return when (api.restoreFile(idToken, driveFileId).getOrElse { throw it }) {
            RemoteTrashActionResult.Success -> {
                syncJobDao.upsertJob(
                    job.copy(
                        status = SyncJobStatus.COMPLETED.name,
                        lastError = null,
                        updatedAt = clock()
                    )
                )
                JobOutcome()
            }
            RemoteTrashActionResult.NotFound404 -> {
                syncJobDao.upsertJob(
                    job.copy(
                        status = SyncJobStatus.WAITING_SERVER_UPDATE.name,
                        lastError = WAITING_SERVER_UPDATE_MESSAGE,
                        updatedAt = clock()
                    )
                )
                JobOutcome(waitingServerUpdate = true)
            }
            RemoteTrashActionResult.Gone404 -> {
                android.util.Log.w(LOG_TAG, "Permanent sync error: gone")
                syncJobDao.upsertJob(
                    job.copy(
                        status = SyncJobStatus.PERMANENT_ERROR.name,
                        lastError = CANT_RESTORE_MESSAGE,
                        updatedAt = clock()
                    )
                )
                JobOutcome(cantRestoreError = true)
            }
        }
    }

    private suspend fun executePurge(
        initialJob: WebVaultSyncJobEntity,
        idToken: String,
        masterKey: ByteArray
    ): JobOutcome {
        var job = initialJob
        val driveFileId = job.driveFileId?.takeIf { it.isNotBlank() }
        if (driveFileId == null) {
            syncJobDao.upsertJob(job.copy(status = SyncJobStatus.COMPLETED.name, updatedAt = clock()))
            return JobOutcome()
        }

        if (job.indexUpdated == 0) {
            updateRemoteIndexWithRetry(idToken, masterKey) { index ->
                val remaining = index.files.filterNot { it.id == driveFileId }
                if (remaining.size != index.files.size) index.copy(files = remaining) else index
            }.getOrElse { throw it }

            job = job.copy(indexUpdated = 1, updatedAt = clock())
            syncJobDao.upsertJob(job)
        }

        val firstPurge = api.purgeFile(idToken, driveFileId)
        val purgeResult = if (firstPurge.isSuccess) {
            firstPurge.getOrThrow()
        } else {
            val firstErr = firstPurge.exceptionOrNull()!!
            if (firstErr is WebVaultApiException && firstErr.httpStatus == 409 && firstErr.errorCode == "not_in_trash") {
                // File was never moved to Drive trash (e.g., deleted before server trash support):
                // trash it on Drive first, then retry /api/purge once.
                api.deleteFile(idToken, driveFileId).getOrElse { throw it }
                api.purgeFile(idToken, driveFileId).getOrElse { throw it }
            } else {
                throw firstErr
            }
        }

        // Only remove local copy once remote purge does not fail
        runCatching { metadataService.deleteMetadata(job.itemId) }
        runCatching { storageService.deletePayload(job.itemId) }
        clearTrackedMarkersForItem(job.itemId, driveFileId, excludeJobId = job.id)

        return when (purgeResult) {
            RemoteTrashActionResult.Success,
            RemoteTrashActionResult.Gone404 -> {
                syncJobDao.upsertJob(
                    job.copy(
                        status = SyncJobStatus.COMPLETED.name,
                        lastError = null,
                        updatedAt = clock()
                    )
                )
                JobOutcome()
            }
            RemoteTrashActionResult.NotFound404 -> {
                syncJobDao.upsertJob(
                    job.copy(
                        status = SyncJobStatus.WAITING_SERVER_UPDATE.name,
                        lastError = WAITING_SERVER_UPDATE_MESSAGE,
                        updatedAt = clock()
                    )
                )
                JobOutcome(waitingServerUpdate = true)
            }
        }
    }

    private suspend fun clearTrackedMarkersForItem(
        itemId: String,
        driveFileId: String?,
        excludeJobId: String? = null
    ) {
        val allJobs = syncJobDao.getAllJobsSync()
        allJobs.forEach { candidate ->
            if (candidate.id != excludeJobId &&
                (candidate.status == SyncJobStatus.DRIVE_TRASHED.name || candidate.status == SyncJobStatus.PERMANENT_ERROR.name) &&
                (candidate.itemId == itemId || (!driveFileId.isNullOrBlank() && candidate.driveFileId == driveFileId))
            ) {
                syncJobDao.deleteJobById(candidate.id)
            }
        }
    }

    private suspend fun enqueueDeferredDeletesIfNeeded(
        idToken: String,
        masterKey: ByteArray
    ) {
        val now = clock()
        val allLocal = metadataService.getAllMetadata().getOrElse { emptyList() }
        val allJobs = syncJobDao.getAllJobsSync()
        val activeStatuses = setOf(
            SyncJobStatus.PENDING.name,
            SyncJobStatus.IN_PROGRESS.name,
            SyncJobStatus.FAILED.name,
            SyncJobStatus.WAITING_SERVER_UPDATE.name
        )

        val trackedDoneOrPermanentDriveIds = allJobs
            .filter { it.status == SyncJobStatus.DRIVE_TRASHED.name || it.status == SyncJobStatus.PERMANENT_ERROR.name }
            .mapNotNull { it.driveFileId }
            .toSet()
        val activeDeleteOrPurgeDriveIds = allJobs
            .filter {
                (it.operation == SyncOperation.DELETE.name || it.operation == SyncOperation.PURGE.name) &&
                    it.status in activeStatuses
            }
            .mapNotNull { it.driveFileId }
            .toSet()
        val activeRestoreDriveIds = allJobs
            .filter { it.operation == SyncOperation.RESTORE.name && it.status in activeStatuses }
            .mapNotNull { it.driveFileId }
            .toSet()
        val activeRestoreItemIds = allJobs
            .filter { it.operation == SyncOperation.RESTORE.name && it.status in activeStatuses }
            .map { it.itemId }
            .toSet()

        val localByDriveId = allLocal
            .filter { !it.driveFileId.isNullOrBlank() }
            .associateBy { it.driveFileId!! }

        val fetchRes = api.getIndex(idToken).getOrElse { err ->
            if (isGoogleNotConnectedError(err)) throw err
            return
        }
        val remoteIndex = when (fetchRes) {
            is WebVaultIndexFetchResult.NotFound -> WebVaultIndex()
            is WebVaultIndexFetchResult.Success ->
                runCatching { WebVaultFormat.decodeIndex(fetchRes.bytes, masterKey) }.getOrNull() ?: return
        }

        val queuedDriveIds = mutableSetOf<String>()
        val remoteDeletedDriveIds = mutableSetOf<String>()

        // 1. Entries in index.bin still marked "deleted" that have not yet been trashed on Drive
        for (entry in remoteIndex.files) {
            if (entry.deletedAtIso() == null) continue
            val driveId = entry.id
            remoteDeletedDriveIds.add(driveId)
            if (driveId in trackedDoneOrPermanentDriveIds ||
                driveId in activeDeleteOrPurgeDriveIds ||
                driveId in activeRestoreDriveIds ||
                driveId in queuedDriveIds
            ) {
                continue
            }
            val localItem = localByDriveId[driveId]
            if (localItem != null) {
                if (localItem.status == VaultItemStatus.ACTIVE) continue
                if (localItem.driveTrashed) continue
                if (localItem.id in activeRestoreItemIds) continue
            }
            queuedDriveIds.add(driveId)
            syncJobDao.upsertJob(
                WebVaultSyncJobEntity(
                    id = UUID.randomUUID().toString(),
                    itemId = localItem?.id ?: "remote_$driveId",
                    driveFileId = driveId,
                    operation = SyncOperation.DELETE.name,
                    status = SyncJobStatus.PENDING.name,
                    indexUpdated = 1,
                    attempts = 0,
                    lastError = null,
                    createdAt = now,
                    updatedAt = now
                )
            )
        }

        // 2. Local TRASHED items with a driveFileId that were never trashed on Drive (e.g., deleted offline)
        for (item in allLocal) {
            if (item.isVersionSnapshot || item.status != VaultItemStatus.TRASHED || item.driveTrashed) continue
            val driveId = item.driveFileId?.takeIf { it.isNotBlank() } ?: continue
            if (driveId in trackedDoneOrPermanentDriveIds ||
                driveId in activeDeleteOrPurgeDriveIds ||
                driveId in activeRestoreDriveIds ||
                driveId in queuedDriveIds ||
                item.id in activeRestoreItemIds
            ) {
                continue
            }
            queuedDriveIds.add(driveId)
            syncJobDao.upsertJob(
                WebVaultSyncJobEntity(
                    id = UUID.randomUUID().toString(),
                    itemId = item.id,
                    driveFileId = driveId,
                    operation = SyncOperation.DELETE.name,
                    status = SyncJobStatus.PENDING.name,
                    indexUpdated = if (driveId in remoteDeletedDriveIds) 1 else 0,
                    attempts = 0,
                    lastError = null,
                    createdAt = now,
                    updatedAt = now
                )
            )
        }
    }

    private suspend fun enforceExpiredRetention(idToken: String, masterKey: ByteArray) {
        val now = clock()
        // 1. Local expired trashed items
        val allLocal = metadataService.getAllMetadata().getOrElse { emptyList() }
        val expiredLocal = allLocal.filter { item ->
            item.status == VaultItemStatus.TRASHED &&
                RecentlyDeletedRetention.isExpired(item.deletedAt ?: item.modifiedAt, now)
        }
        val activePurgeDriveIds = syncJobDao.getActiveJobsSync()
            .filter { it.operation == SyncOperation.PURGE.name }
            .mapNotNull { it.driveFileId }
            .toMutableSet()

        for (item in expiredLocal) {
            runCatching { metadataService.deleteMetadata(item.id) }
            runCatching { storageService.deletePayload(item.id) }
            val driveId = item.driveFileId
            if (!driveId.isNullOrBlank() && activePurgeDriveIds.add(driveId)) {
                syncJobDao.upsertJob(
                    WebVaultSyncJobEntity(
                        id = UUID.randomUUID().toString(),
                        itemId = item.id,
                        driveFileId = driveId,
                        operation = SyncOperation.PURGE.name,
                        status = SyncJobStatus.PENDING.name,
                        indexUpdated = 0,
                        attempts = 0,
                        lastError = null,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
        }

        // 2. Remote index entries whose "deleted" timestamp is >= 30 days old (from any device)
        val fetched = api.getIndex(idToken).getOrElse { err ->
            if (isGoogleNotConnectedError(err)) throw err
            return
        } as? WebVaultIndexFetchResult.Success ?: return
        val remoteIndex = runCatching { WebVaultFormat.decodeIndex(fetched.bytes, masterKey) }.getOrNull() ?: return
        val expiredRemoteIds = remoteIndex.files.mapNotNull { entry ->
            val deletedMs = entry.deletedAtIso()?.let { WebVaultFormat.parseIsoUtcEpochMs(it) } ?: return@mapNotNull null
            if (RecentlyDeletedRetention.isExpired(deletedMs, now)) entry.id else null
        }

        for (driveId in expiredRemoteIds) {
            if (!activePurgeDriveIds.contains(driveId)) {
                val matchingLocal = allLocal.firstOrNull { it.driveFileId == driveId }
                val itemId = matchingLocal?.id ?: "remote_$driveId"
                if (matchingLocal != null) {
                    runCatching { metadataService.deleteMetadata(matchingLocal.id) }
                    runCatching { storageService.deletePayload(matchingLocal.id) }
                }
                syncJobDao.upsertJob(
                    WebVaultSyncJobEntity(
                        id = UUID.randomUUID().toString(),
                        itemId = itemId,
                        driveFileId = driveId,
                        operation = SyncOperation.PURGE.name,
                        status = SyncJobStatus.PENDING.name,
                        indexUpdated = 0,
                        attempts = 0,
                        lastError = null,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
        }
    }

    private suspend fun enqueueMissingActiveUploads() {
        val activeItems = metadataService.getAllMetadata().getOrElse { emptyList() }
            .filter { !it.isVersionSnapshot && it.status == VaultItemStatus.ACTIVE && it.driveFileId.isNullOrBlank() }
        val now = clock()
        for (item in activeItems) {
            val existing = syncJobDao.getJobsForItemSync(item.id)
            if (existing.none { it.operation == SyncOperation.UPLOAD.name && it.status != SyncJobStatus.COMPLETED.name }) {
                syncJobDao.upsertJob(
                    WebVaultSyncJobEntity(
                        id = UUID.randomUUID().toString(),
                        itemId = item.id,
                        driveFileId = null,
                        operation = SyncOperation.UPLOAD.name,
                        status = SyncJobStatus.PENDING.name,
                        indexUpdated = 0,
                        attempts = 0,
                        lastError = null,
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
        }
    }

    private suspend fun updateRemoteIndexWithRetry(
        idToken: String,
        masterKey: ByteArray,
        mutator: (WebVaultIndex) -> WebVaultIndex
    ): Result<Unit> {
        for (attempt in 0..MAX_INDEX_CONFLICT_RETRIES) {
            val fetch = api.getIndex(idToken).getOrElse { return Result.failure(it) }
            val (currentIndex, version) = when (fetch) {
                is WebVaultIndexFetchResult.NotFound -> WebVaultIndex() to null
                is WebVaultIndexFetchResult.Success -> {
                    val decoded = try {
                        WebVaultFormat.decodeIndex(fetch.bytes, masterKey)
                    } catch (e: Exception) {
                        return Result.failure(e)
                    }
                    decoded to fetch.version
                }
            }

            val updatedIndex = mutator(currentIndex)
            val encodedBytes = WebVaultFormat.encodeIndex(updatedIndex, masterKey)
            val putRes = api.putIndex(idToken, encodedBytes, version).getOrElse { return Result.failure(it) }
            when (putRes) {
                is PutIndexResult.Success -> return Result.success(Unit)
                PutIndexResult.Conflict409 -> {
                    if (attempt == MAX_INDEX_CONFLICT_RETRIES) {
                        return Result.failure(IOException("Index update failed after 409 conflicts"))
                    }
                }
            }
        }
        return Result.failure(IOException("Index update exhausted retries"))
    }

    private suspend fun getValidIdToken(): Result<String> {
        return tokenMutex.withLock {
            val now = clock()
            val cached = cachedIdToken
            if (!cached.isNullOrBlank() && now < idTokenExpiresAtMs - 60_000L) {
                return@withLock Result.success(cached)
            }
            val apiKey = apiKeyProvider().trim()
            val refreshToken = store.getRefreshToken()
                ?: return@withLock Result.failure(IllegalStateException("Missing encrypted refresh token"))
            val refreshed = authClient.refreshIdToken(apiKey, refreshToken)
                .getOrElse { return@withLock Result.failure(it) }
            cachedIdToken = refreshed.idToken
            idTokenExpiresAtMs = now + (refreshed.expiresInSeconds * 1000L)
            if (refreshed.refreshToken.isNotBlank() && refreshed.refreshToken != refreshToken) {
                store.updateRefreshToken(refreshed.refreshToken)
            }
            Result.success(refreshed.idToken)
        }
    }

    private suspend fun openPlaintextInputStream(itemId: String): Result<InputStream> {
        val storageImpl = storageService as? StorageServiceImpl
        val payloadFile = storageImpl?.resolvePayloadFileForRead(itemId)?.getOrNull()
        if (payloadFile != null && payloadFile.exists()) {
            if (ChunkedVideoCrypto.isV2File(payloadFile)) {
                return try {
                    val header = ChunkedVideoCrypto.readHeaderFromFile(payloadFile)
                    Result.success(V2ChunkedDecryptInputStream(payloadFile, header, itemId, encryptionService))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            val encryptedBytes = try {
                payloadFile.readBytes()
            } catch (e: Exception) {
                return Result.failure(e)
            }
            val decrypted = encryptionService.decrypt(encryptedBytes)
                .getOrElse { return Result.failure(it) }
            return Result.success(ZeroingByteArrayInputStream(decrypted))
        }

        val encryptedBytes = storageService.readEncryptedPayload(itemId)
            .getOrElse { return Result.failure(it) }
        val decrypted = if (ChunkedVideoCrypto.isV2Magic(encryptedBytes)) {
            ChunkedVideoCrypto.decryptV2BytesToByteArray(encryptedBytes, itemId, encryptionService)
        } else {
            encryptionService.decrypt(encryptedBytes)
        }.getOrElse { return Result.failure(it) }
        return Result.success(ZeroingByteArrayInputStream(decrypted))
    }

    private fun inferMimeType(payload: VaultItemPayload?): String {
        return when (payload) {
            is VaultItemPayload.Image -> payload.mimeType
            is VaultItemPayload.Video -> payload.mimeType
            is VaultItemPayload.Document -> payload.mimeType
            else -> "application/octet-stream"
        }
    }

    private fun recordGlobalError(
        message: String?,
        extraSecrets: Iterable<String> = emptyList(),
        extraSecretChars: Iterable<CharArray> = emptyList()
    ) {
        val clean = if (message.isNullOrBlank()) {
            null
        } else {
            WebVaultSecretSanitizer.sanitizeMessage(
                rawMessage = message,
                extraSecrets = extraSecrets,
                extraSecretChars = extraSecretChars
            )
        }
        store.setLastError(clean)
        _lastErrorFlow.value = clean
    }
}
