package com.example.ui.settings

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.data.SecurityPreferences
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.webvault.WebVaultSyncCoordinator
import com.example.data.webvault.WebVaultSyncUiState
import com.example.domain.PinValidator
import com.example.security.PinHasher
import com.example.security.RecoveryCodeManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.*
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private object BackupRestoreCoordinator {
    val mutex = Mutex()
    val activeSubmission = AtomicBoolean(false)
}

internal data class ImportExecutionOutcome(
    val result: Result<Unit>,
    val databaseRebound: Boolean
)

class SettingsViewModel(
    private val context: Context,
    private val securityPreferences: SecurityPreferences,
    private val auditLogService: AuditLogService? = null,
    private val auditLogServiceProvider: (() -> AuditLogService?)? = null,
    private val backupRestoreManager: BackupRestoreManager = BackupRestoreManager(context),
    private val webVaultSyncCoordinator: WebVaultSyncCoordinator? = null
) : ViewModel() {

    companion object {
        fun computeDarkTheme(appTheme: String, systemDark: Boolean): Boolean {
            return when (appTheme.uppercase(java.util.Locale.ROOT)) {
                "LIGHT" -> false
                "DARK" -> true
                else -> systemDark
            }
        }

        fun computeColumnCount(gridSize: Int): Int {
            return gridSize.coerceIn(2, 5)
        }

        fun computeClipboardDelayMs(timeoutSeconds: Int): Long {
            return if (timeoutSeconds <= 0) 0L else timeoutSeconds * 1000L
        }

        fun isSensitiveActionAllowed(requirePin: Boolean, isPinVerified: Boolean): Boolean {
            return !requirePin || isPinVerified
        }
    }

    private val _autoLockTimeout = MutableStateFlow(securityPreferences.autoLockTimeoutSeconds)
    val autoLockTimeout = _autoLockTimeout.asStateFlow()

    private val _sessionTimeout = MutableStateFlow(securityPreferences.sessionTimeoutSeconds)
    val sessionTimeout = _sessionTimeout.asStateFlow()

    private val _clipboardClearTimeout = MutableStateFlow(securityPreferences.clipboardClearTimeoutSeconds)
    val clipboardClearTimeout = _clipboardClearTimeout.asStateFlow()

    private val _appTheme = MutableStateFlow(securityPreferences.appTheme)
    val appTheme = _appTheme.asStateFlow()

    private val _gridSize = MutableStateFlow(securityPreferences.gridSize)
    val gridSize = _gridSize.asStateFlow()

    private val _requirePinForSensitive = MutableStateFlow(securityPreferences.requirePinForSensitive)
    val requirePinForSensitive = _requirePinForSensitive.asStateFlow()

    private val _isBackupInProgress = MutableStateFlow(false)
    val isBackupInProgress = _isBackupInProgress.asStateFlow()

    private val _isRestoreInProgress = MutableStateFlow(false)
    val isRestoreInProgress = _isRestoreInProgress.asStateFlow()

    private val _isCachePurgeInProgress = MutableStateFlow(false)
    val isCachePurgeInProgress = _isCachePurgeInProgress.asStateFlow()

    private val _fallbackWebVaultSyncState = MutableStateFlow(
        WebVaultSyncUiState(hasApiKey = BuildConfig.WEB_FIREBASE_API_KEY.isNotBlank())
    )
    val webVaultSyncState: StateFlow<WebVaultSyncUiState> =
        webVaultSyncCoordinator?.uiState ?: _fallbackWebVaultSyncState.asStateFlow()

    private val preferenceChangeListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _autoLockTimeout.value = securityPreferences.autoLockTimeoutSeconds
        _sessionTimeout.value = securityPreferences.sessionTimeoutSeconds
        _clipboardClearTimeout.value = securityPreferences.clipboardClearTimeoutSeconds
        _appTheme.value = securityPreferences.appTheme
        _gridSize.value = securityPreferences.gridSize
        _requirePinForSensitive.value = securityPreferences.requirePinForSensitive
    }

    init {
        securityPreferences.registerOnChangeListener(preferenceChangeListener)
    }

    override fun onCleared() {
        securityPreferences.unregisterOnChangeListener(preferenceChangeListener)
        super.onCleared()
    }

    private fun resolveAuditLogService(): AuditLogService? {
        return auditLogServiceProvider?.invoke() ?: auditLogService
    }

    fun saveAutoLockTimeout(seconds: Int) {
        securityPreferences.autoLockTimeoutSeconds = seconds
        _autoLockTimeout.value = seconds
    }

    fun saveSessionTimeout(seconds: Int) {
        securityPreferences.sessionTimeoutSeconds = seconds
        _sessionTimeout.value = seconds
    }

    fun saveClipboardClearTimeout(seconds: Int) {
        securityPreferences.clipboardClearTimeoutSeconds = seconds
        _clipboardClearTimeout.value = seconds
    }

    fun saveAppTheme(theme: String) {
        securityPreferences.appTheme = theme
        _appTheme.value = theme
    }

    fun saveGridSize(size: Int) {
        securityPreferences.gridSize = size
        _gridSize.value = size
    }

    fun saveRequirePinForSensitive(required: Boolean) {
        securityPreferences.requirePinForSensitive = required
        _requirePinForSensitive.value = required
    }

    fun refreshWebVaultSyncFlags() {
        webVaultSyncCoordinator?.refreshUiFlags()
    }

    fun connectWebVault(
        email: String,
        passwordChars: CharArray,
        passphraseChars: CharArray,
        onComplete: (Result<Unit>) -> Unit
    ) {
        val coordinator = webVaultSyncCoordinator
        if (coordinator == null) {
            passwordChars.fill('\u0000')
            passphraseChars.fill('\u0000')
            onComplete(Result.failure(IllegalStateException("Website Drive sync unavailable.")))
            return
        }
        viewModelScope.launch {
            val result = coordinator.connect(email, passwordChars, passphraseChars)
            onComplete(result)
        }
    }

    fun syncWebVaultNow() {
        val coordinator = webVaultSyncCoordinator ?: return
        viewModelScope.launch {
            coordinator.runPendingSync(forceImmediate = true)
        }
    }

    fun disconnectWebVault() {
        val coordinator = webVaultSyncCoordinator ?: return
        viewModelScope.launch {
            coordinator.disconnect()
        }
    }

    fun clearCaches(): Result<Unit> {
        if (!BackupRestoreCoordinator.activeSubmission.compareAndSet(false, true)) {
            return Result.failure(IllegalStateException("Cache purge unavailable while a backup or restore operation is in progress."))
        }
        if (_isBackupInProgress.value || _isRestoreInProgress.value || _isCachePurgeInProgress.value || !BackupRestoreCoordinator.mutex.tryLock()) {
            BackupRestoreCoordinator.activeSubmission.set(false)
            return Result.failure(IllegalStateException("Cache purge unavailable while a backup or restore operation is in progress."))
        }
        _isCachePurgeInProgress.value = true
        return try {
            purgeGenericCacheEntries(context.cacheDir)
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    resolveAuditLogService()?.logEvent(
                        eventType = AuditEventType.MANUAL_PURGE,
                        description = "User manually purged all temporary caches and sharing caches.",
                        severity = AuditLogSeverity.WARNING
                    )
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            _isCachePurgeInProgress.value = false
            BackupRestoreCoordinator.mutex.unlock()
            BackupRestoreCoordinator.activeSubmission.set(false)
        }
    }

    fun clearCaches(onComplete: (Result<Unit>) -> Unit) {
        if (!BackupRestoreCoordinator.activeSubmission.compareAndSet(false, true)) {
            onComplete(Result.failure(IllegalStateException("Cache purge unavailable while a backup or restore operation is in progress.")))
            return
        }
        if (_isBackupInProgress.value || _isRestoreInProgress.value || _isCachePurgeInProgress.value || BackupRestoreCoordinator.mutex.isLocked) {
            BackupRestoreCoordinator.activeSubmission.set(false)
            onComplete(Result.failure(IllegalStateException("Cache purge unavailable while a backup or restore operation is in progress.")))
            return
        }
        _isCachePurgeInProgress.value = true
        viewModelScope.launch {
            var result: Result<Unit>? = null
            try {
                result = withContext(Dispatchers.IO) {
                    runClearCaches()
                }
            } finally {
                _isCachePurgeInProgress.value = false
                BackupRestoreCoordinator.activeSubmission.set(false)
            }
            result?.let(onComplete)
        }
    }

    internal suspend fun runClearCaches(): Result<Unit> {
        return BackupRestoreCoordinator.mutex.withLock {
            try {
                purgeGenericCacheEntries(context.cacheDir)
                runCatching {
                    resolveAuditLogService()?.logEvent(
                        eventType = AuditEventType.MANUAL_PURGE,
                        description = "User manually purged all temporary caches and sharing caches.",
                        severity = AuditLogSeverity.WARNING
                    )
                }
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                _isCachePurgeInProgress.value = false
            }
        }
    }

    private fun purgeGenericCacheEntries(cacheDir: File) {
        if (!cacheDir.exists()) return
        val children = cacheDir.listFiles() ?: return
        for (child in children) {
            val name = child.name
            val isProtected = name == BackupRestoreManager.STAGING_PARENT_DIR ||
                name == BackupRestoreManager.EXPORT_STAGING_DIR ||
                name == "backup_recovery" ||
                name.startsWith("backup_export_") ||
                name.startsWith("backup_temp") ||
                name.startsWith("backup_recovery")
            if (isProtected) continue
            if (!child.deleteRecursively()) {
                throw IOException("Failed to purge cache entry: $name")
            }
        }
    }

    fun clearClipboard(context: Context): Result<Unit> {
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                clipboard.clearPrimaryClip()
            } else {
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("", ""))
            }
            viewModelScope.launch(Dispatchers.IO) {
                resolveAuditLogService()?.logEvent(
                    eventType = AuditEventType.CLIPBOARD_AUTO_CLEARED,
                    description = "Clipboard manually cleared by user request.",
                    severity = AuditLogSeverity.INFO
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun changePin(oldPin: String, newPin: String): Result<Unit> {
        return try {
            val currentSalt = securityPreferences.pinSalt
            val currentHash = securityPreferences.pinHash

            if (!PinHasher.verifyPin(oldPin, currentSalt, currentHash)) {
                viewModelScope.launch(Dispatchers.IO) {
                    resolveAuditLogService()?.logEvent(
                        eventType = AuditEventType.VAULT_PIN_FAILURE,
                        description = "Failed attempt to change Vault PIN: Incorrect old PIN.",
                        severity = AuditLogSeverity.WARNING
                    )
                }
                return Result.failure(Exception("Incorrect old PIN entered."))
            }

            val pinValidationError = PinValidator.getPinError(newPin)
            if (pinValidationError != null) {
                return Result.failure(IllegalArgumentException(pinValidationError))
            }

            val newSalt = PinHasher.generateSalt()
            val newHash = PinHasher.hashPin(newPin, newSalt)

            securityPreferences.pinSalt = newSalt
            securityPreferences.pinHash = newHash

            viewModelScope.launch(Dispatchers.IO) {
                resolveAuditLogService()?.logEvent(
                    eventType = AuditEventType.VAULT_PIN_SUCCESS,
                    description = "Vault PIN changed successfully.",
                    severity = AuditLogSeverity.WARNING
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Regenerates 5 new single-use recovery codes after verifying Vault PIN.
     * All previously stored codes are immediately invalidated and replaced with salted PBKDF2 hashes.
     */
    fun regenerateRecoveryCodes(vaultPin: String): Result<List<String>> {
        return try {
            val currentSalt = securityPreferences.pinSalt
            val currentHash = securityPreferences.pinHash

            if (!PinHasher.verifyPin(vaultPin, currentSalt, currentHash)) {
                viewModelScope.launch(Dispatchers.IO) {
                    runCatching {
                        resolveAuditLogService()?.logEvent(
                            eventType = AuditEventType.VAULT_PIN_FAILURE,
                            description = "Failed attempt to regenerate recovery codes: Incorrect PIN.",
                            severity = AuditLogSeverity.WARNING
                        )
                    }
                }
                return Result.failure(Exception("Incorrect Vault PIN entered."))
            }

            val newCodes = RecoveryCodeManager.generateRecoveryCodes(5)
            securityPreferences.saveRecoveryCodes(newCodes)

            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    resolveAuditLogService()?.logEvent(
                        eventType = AuditEventType.RECOVERY_CODES_REGENERATED,
                        description = "Recovery codes regenerated successfully.",
                        severity = AuditLogSeverity.WARNING
                    )
                }
            }

            Result.success(newCodes)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // Part 8 & Part 9: Secure Backup & Recovery
    fun exportBackup(password: String, destinationFile: File, onComplete: (Result<Unit>) -> Unit) {
        if (!BackupRestoreCoordinator.activeSubmission.compareAndSet(false, true)) {
            onComplete(Result.failure(BackupRestoreError.CommitFailed("Another backup, restore, or cache operation is already in progress.")))
            return
        }
        if (BackupRestoreCoordinator.mutex.isLocked) {
            BackupRestoreCoordinator.activeSubmission.set(false)
            onComplete(Result.failure(BackupRestoreError.CommitFailed("Another backup, restore, or cache operation is already in progress.")))
            return
        }
        _isBackupInProgress.value = true
        viewModelScope.launch {
            var result: Result<Unit>? = null
            try {
                result = withContext(Dispatchers.IO) {
                    runExportBackup(password, destinationFile)
                }
            } finally {
                _isBackupInProgress.value = false
                BackupRestoreCoordinator.activeSubmission.set(false)
            }
            result?.let(onComplete)
        }
    }

    internal suspend fun runExportBackup(
        password: String,
        destinationFile: File,
        beforeExportPublishHook: (() -> Unit)? = null
    ): Result<Unit> {
        var tempZip: File? = null
        var tempDest: File? = null
        return BackupRestoreCoordinator.mutex.withLock {
            try {
                RestoreRecoveryManager.ensureReconciledOrThrow(context)
                // Ensure the database is opened and WAL changes are flushed to disk
                val db = VaultDatabase.getInstance(context)
                db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { cursor ->
                    cursor.moveToFirst()
                }

                // Prepare files to package
                val dbFile = context.getDatabasePath("vault_metadata.db")
                val dbWal = context.getDatabasePath("vault_metadata.db-wal")
                val dbShm = context.getDatabasePath("vault_metadata.db-shm")
                val dbFiles = listOf(dbFile, dbWal, dbShm).filter { it.exists() }
                val vaultRoot = File(context.filesDir, "vault")

                val exportStagingDir = BackupRestoreManager.resolveExportStagingParent(context)
                if (!exportStagingDir.exists() && !exportStagingDir.mkdirs()) {
                    throw IOException("Failed to initialize protected backup staging directory.")
                }

                val estimatedBytes = dbFiles.sumOf { it.length() } + calculateDirectoryBytes(vaultRoot)
                val destParent = destinationFile.parentFile ?: context.filesDir
                backupRestoreManager.checkExportResourceBudget(
                    stagingDir = exportStagingDir,
                    destinationDir = destParent,
                    estimatedPayloadBytes = estimatedBytes
                ).getOrThrow()

                // Create a unique temporary zip file in protected staging using bounded streaming I/O
                tempZip = File(exportStagingDir, "backup_export_${UUID.randomUUID()}.zip")
                ZipOutputStream(BufferedOutputStream(FileOutputStream(tempZip))).use { out ->
                    dbFiles.forEach { file ->
                        currentCoroutineContext().ensureActive()
                        val entryName = "databases/${file.name}"
                        out.putNextEntry(ZipEntry(entryName))
                        streamFileToOutput(file, out)
                        out.closeEntry()
                    }
                    if (vaultRoot.exists()) {
                        packFolder(vaultRoot, vaultRoot, out)
                    }
                }

                currentCoroutineContext().ensureActive()
                val zipLength = tempZip!!.length()
                val projectedArchiveBytes = if (password.isNotEmpty()) {
                    zipLength + BackupRestoreManager.ENCRYPTED_ARCHIVE_OVERHEAD_BYTES
                } else {
                    zipLength
                }
                backupRestoreManager.checkArchiveSizeLimit(projectedArchiveBytes).getOrThrow()
                if (password.isNotEmpty()) {
                    backupRestoreManager.checkLegacyDecryptBudget(projectedArchiveBytes).getOrThrow()
                }
                if (!destParent.exists() && !destParent.mkdirs()) {
                    throw IOException("Failed to prepare backup destination directory.")
                }
                backupRestoreManager.ensureSufficientStorage(destParent, projectedArchiveBytes)

                tempDest = File(destParent, ".${destinationFile.name}.${UUID.randomUUID()}.tmp")
                if (password.isNotEmpty()) {
                    encryptBackupFileStreaming(tempZip!!, tempDest!!, password)
                } else {
                    FileOutputStream(tempDest!!).use { out ->
                        streamFileToOutput(tempZip!!, out)
                        out.flush()
                    }
                }

                // Re-check actual finished archive length against bounds and same-device legacy decrypt budget
                // prior to publishing over any previous backup file.
                val actualArchiveBytes = tempDest!!.length()
                backupRestoreManager.checkArchiveSizeLimit(actualArchiveBytes).getOrThrow()
                if (password.isNotEmpty()) {
                    backupRestoreManager.checkLegacyDecryptBudget(actualArchiveBytes).getOrThrow()
                }

                currentCoroutineContext().ensureActive()
                beforeExportPublishHook?.invoke()
                currentCoroutineContext().ensureActive()

                publishCompletedBackup(tempDest!!, destinationFile)
                tempDest = null

                runCatching {
                    resolveAuditLogService()?.logEvent(
                        eventType = AuditEventType.ITEM_EXPORTED,
                        description = "Full secure backup exported. Password Protected: ${password.isNotEmpty()}",
                        severity = AuditLogSeverity.WARNING
                    )
                }

                Result.success(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                tempZip?.delete()
                tempDest?.delete()
                _isBackupInProgress.value = false
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26FilePublisher {
        fun tryMoveReplacing(source: File, destination: File): Boolean {
            return try {
                Files.move(
                    source.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
                true
            } catch (_: AtomicMoveNotSupportedException) {
                try {
                    Files.move(
                        source.toPath(),
                        destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    true
                } catch (_: Exception) {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun publishCompletedBackup(tempFile: File, destinationFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (Api26FilePublisher.tryMoveReplacing(tempFile, destinationFile)) {
                return
            }
        }
        if (tempFile.renameTo(destinationFile)) {
            return
        }

        val destParent = destinationFile.parentFile ?: context.filesDir
        var stashFile: File? = null
        if (destinationFile.exists()) {
            val candidate = File(destParent, ".${destinationFile.name}.${UUID.randomUUID()}.prev")
            if (!destinationFile.renameTo(candidate)) {
                throw IOException("Failed to preserve existing backup prior to replacement.")
            }
            stashFile = candidate
        }

        try {
            val buffer = ByteArray(BackupRestoreManager.COPY_BUFFER_SIZE)
            FileInputStream(tempFile).use { input ->
                FileOutputStream(destinationFile).use { output ->
                    while (true) {
                        if (Thread.currentThread().isInterrupted) {
                            throw InterruptedIOException("Backup publication interrupted.")
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            tempFile.delete()
            stashFile?.delete()
        } catch (t: Throwable) {
            destinationFile.delete()
            if (stashFile != null && stashFile.exists()) {
                stashFile.renameTo(destinationFile)
            }
            throw t
        }
    }

    fun importBackup(
        password: String,
        backupFile: File,
        onDatabaseRebound: () -> Unit = {},
        onComplete: (Result<Unit>) -> Unit
    ) {
        if (!BackupRestoreCoordinator.activeSubmission.compareAndSet(false, true)) {
            onComplete(Result.failure(BackupRestoreError.CommitFailed("A restore or backup operation is already in progress.")))
            return
        }
        if (BackupRestoreCoordinator.mutex.isLocked) {
            BackupRestoreCoordinator.activeSubmission.set(false)
            onComplete(Result.failure(BackupRestoreError.CommitFailed("A restore or backup operation is already in progress.")))
            return
        }
        _isRestoreInProgress.value = true
        viewModelScope.launch {
            var outcome: ImportExecutionOutcome? = null
            try {
                outcome = withContext(Dispatchers.IO) {
                    runImportBackupDetailed(password, backupFile)
                }
            } finally {
                _isRestoreInProgress.value = false
                BackupRestoreCoordinator.activeSubmission.set(false)
            }
            val completedOutcome = outcome ?: return@launch
            onComplete(completedOutcome.result)
            if (completedOutcome.databaseRebound && completedOutcome.result.isFailure) {
                onDatabaseRebound()
            }
        }
    }

    internal suspend fun runImportBackup(
        password: String,
        backupFile: File,
        beforeTargetWriteHook: ((File) -> Unit)? = null,
        postRestoreVerifyHook: ((VaultDatabase) -> Unit)? = null
    ): Result<Unit> {
        return runImportBackupDetailed(
            password = password,
            backupFile = backupFile,
            beforeTargetWriteHook = beforeTargetWriteHook,
            postRestoreVerifyHook = postRestoreVerifyHook
        ).result
    }

    internal suspend fun runImportBackupDetailed(
        password: String,
        backupFile: File,
        beforeTargetWriteHook: ((File) -> Unit)? = null,
        postRestoreVerifyHook: ((VaultDatabase) -> Unit)? = null
    ): ImportExecutionOutcome {
        var stagedRestore: BackupRestoreManager.StagedRestore? = null
        var databaseClosedOrMutated = false
        var inProcessRestoreEntered = false
        val vaultRoot = File(context.filesDir, "vault")
        return BackupRestoreCoordinator.mutex.withLock {
            try {
                RestoreRecoveryManager.beginInProcessRestore(context)
                inProcessRestoreEntered = true
                val dbDir = context.getDatabasePath("vault_metadata.db").parentFile ?: context.filesDir

                // 1. Validate, decrypt, verify ZIP structure, and stage completely BEFORE touching
                // live storage or closing the active Room database.
                stagedRestore = backupRestoreManager.prepareStagedRestore(
                    backupFile = backupFile,
                    password = password,
                    liveDbDir = dbDir,
                    liveVaultRoot = vaultRoot
                ).getOrThrow()

                // 2. Coordinate with in-process vault file operations & startup recovery during live commit
                StorageServiceImpl.withVaultRestoreLock(vaultRoot) {
                    VaultDatabase.checkpointIfOpen(context)
                    databaseClosedOrMutated = true
                    VaultDatabase.closeAndClearInstance()

                    val commitResult = stagedRestore!!.commitToLive(
                        liveDbDir = dbDir,
                        liveVaultRoot = vaultRoot,
                        deferVerifiedState = true,
                        beforeTargetWriteHook = beforeTargetWriteHook
                    )
                    if (commitResult.isFailure) {
                        reopenDatabaseBestEffort()
                        VaultDatabase.notifyDatabaseReopened()
                        StorageServiceImpl.resetCoordinatorForVault(vaultRoot)
                        throw commitResult.exceptionOrNull()
                            ?: BackupRestoreError.CommitFailed("Backup restoration failed during live commit.")
                    }

                    // 3. Reopen and verify the restored Room database before marking journal VERIFIED
                    val verifyResult = verifyRestoredDatabase(postRestoreVerifyHook)
                    if (verifyResult.isFailure) {
                        VaultDatabase.closeAndClearInstance()
                        val rollbackResult = stagedRestore!!.rollback(dbDir, vaultRoot)
                        if (rollbackResult.isFailure) {
                            stagedRestore!!.markRecoveryArtifactsRetained()
                        }
                        reopenDatabaseBestEffort()
                        VaultDatabase.notifyDatabaseReopened()
                        StorageServiceImpl.resetCoordinatorForVault(vaultRoot)
                        if (rollbackResult.isFailure) {
                            throw BackupRestoreError.CommitFailed(
                                "Restored database failed verification and rollback could not restore all prior files; recovery artifacts retained.",
                                verifyResult.exceptionOrNull() ?: rollbackResult.exceptionOrNull()
                            )
                        }
                        throw verifyResult.exceptionOrNull()
                            ?: BackupRestoreError.CommitFailed("Restored database failed integrity verification.")
                    }

                    stagedRestore!!.markCommitVerified()
                    stagedRestore!!.cleanup()
                    VaultDatabase.notifyDatabaseReopened()
                    StorageServiceImpl.resetCoordinatorForVault(vaultRoot)
                }

                // 4. Record audit event on the freshly reopened database
                runCatching {
                    resolveAuditLogService()?.logEvent(
                        eventType = AuditEventType.ITEM_RESTORED,
                        description = "Full vault restoration from backup completed.",
                        severity = AuditLogSeverity.CRITICAL
                    )
                }

                ImportExecutionOutcome(Result.success(Unit), databaseRebound = true)
            } catch (e: CancellationException) {
                if (databaseClosedOrMutated) {
                    stagedRestore?.markRecoveryArtifactsRetained()
                    reopenDatabaseBestEffort()
                    VaultDatabase.notifyDatabaseReopened()
                    StorageServiceImpl.resetCoordinatorForVault(vaultRoot)
                }
                throw e
            } catch (e: Exception) {
                val sanitized = when (e) {
                    is BackupRestoreError -> e
                    is StartupRecoveryBlockedException -> e
                    else -> BackupRestoreError.CommitFailed("Backup restoration failed cleanly.", e)
                }
                ImportExecutionOutcome(Result.failure(sanitized), databaseRebound = databaseClosedOrMutated)
            } finally {
                stagedRestore?.cleanup()
                if (inProcessRestoreEntered) {
                    RestoreRecoveryManager.endInProcessRestore()
                }
                _isRestoreInProgress.value = false
            }
        }
    }

    private suspend fun verifyRestoredDatabase(
        postRestoreVerifyHook: ((VaultDatabase) -> Unit)?
    ): Result<Unit> {
        return try {
            val reopenedDb = VaultDatabase.getInstanceForRestoreVerification(context)
            val sqliteDb = reopenedDb.openHelper.writableDatabase
            val quickCheckOk = sqliteDb.query("PRAGMA quick_check").use { cursor ->
                cursor.moveToFirst() && cursor.getString(0).equals("ok", ignoreCase = true)
            }
            if (!quickCheckOk) {
                return Result.failure(BackupRestoreError.CommitFailed("Restored database failed SQLite quick check."))
            }
            reopenedDb.vaultDao().getAllItemsSync()
            postRestoreVerifyHook?.invoke(reopenedDb)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(BackupRestoreError.CommitFailed("Restored database failed validation.", e))
        }
    }

    private fun reopenDatabaseBestEffort() {
        try {
            VaultDatabase.getInstanceForRestoreVerification(context).openHelper.writableDatabase
        } catch (_: Exception) {
            // Best-effort reopen after rollback; original restore failure still propagates
        }
    }

    private fun calculateDirectoryBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        val children = dir.listFiles() ?: return 0L
        var total = 0L
        for (child in children) {
            total += if (child.isDirectory) calculateDirectoryBytes(child) else child.length()
        }
        return total
    }

    private fun packFolder(root: File, current: File, out: ZipOutputStream) {
        val files = current.listFiles() ?: return
        for (file in files) {
            if (file.isDirectory) {
                packFolder(root, file, out)
            } else {
                val relativePath = file.absolutePath.substring(root.parentFile.absolutePath.length + 1)
                out.putNextEntry(ZipEntry(relativePath))
                streamFileToOutput(file, out)
                out.closeEntry()
            }
        }
    }

    private fun streamFileToOutput(file: File, out: OutputStream) {
        val buffer = ByteArray(BackupRestoreManager.COPY_BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                out.write(buffer, 0, read)
            }
        }
    }

    private fun encryptBackupFileStreaming(sourceZip: File, destFile: File, password: String) {
        val random = SecureRandom()
        val salt = ByteArray(16).apply { random.nextBytes(this) }
        val iv = ByteArray(12).apply { random.nextBytes(this) }
        val passwordChars = password.toCharArray()
        var keyBytes: ByteArray? = null
        val spec = PBEKeySpec(passwordChars, salt, 100000, 256)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val tmp = factory.generateSecret(spec)
            keyBytes = tmp.encoded
            val secretKey = SecretKeySpec(keyBytes, "AES")

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))

            val buffer = ByteArray(BackupRestoreManager.COPY_BUFFER_SIZE)
            FileInputStream(sourceZip).use { input ->
                FileOutputStream(destFile).use { output ->
                    output.write(salt)
                    output.write(iv)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        val encryptedChunk = cipher.update(buffer, 0, read)
                        if (encryptedChunk != null && encryptedChunk.isNotEmpty()) {
                            output.write(encryptedChunk)
                        }
                    }
                    val finalChunk = cipher.doFinal()
                    if (finalChunk != null && finalChunk.isNotEmpty()) {
                        output.write(finalChunk)
                    }
                    output.flush()
                }
            }
        } finally {
            passwordChars.fill('\u0000')
            spec.clearPassword()
            keyBytes?.fill(0)
            salt.fill(0)
            iv.fill(0)
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val appContext = context.applicationContext
            val securityPreferences = SecurityPreferences(appContext)

            return SettingsViewModel(
                context = appContext,
                securityPreferences = securityPreferences,
                auditLogServiceProvider = {
                    AuditLogServiceImpl(VaultDatabase.liveAuditLogDao(appContext), appContext)
                },
                webVaultSyncCoordinator = WebVaultSyncCoordinator.getInstance(appContext)
            ) as T
        }
    }
}
