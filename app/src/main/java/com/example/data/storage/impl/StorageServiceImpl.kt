package com.example.data.storage.impl

import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import com.example.data.storage.contract.StorageService
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.ui.settings.RestoreRecoveryManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Implementation of [StorageService] managing encrypted payload files and sandbox storage directory structure.
 * Secure Directory Layout:
 * app_private_files/vault/
 *   ├── images/
 *   ├── videos/
 *   ├── documents/
 *   ├── passwords/
 *   ├── notes/
 *   ├── emails/
 *   ├── thumbnails/
 *   ├── trash/
 *   ├── quarantine/
 *   └── temp/
 */
class StorageServiceImpl(
    private val context: Context
) : StorageService {

    internal data class EncryptedPayloadSnapshot(
        val encryptedBytes: ByteArray,
        val revision: Long,
        val ciphertextSha256: String,
        val lifecycleState: VaultFileLifecycleState
    )

    internal data class FileIntegritySnapshot(
        val file: File,
        val revision: Long,
        val ciphertextSha256: String,
        val lifecycleState: VaultFileLifecycleState
    )

    private class VaultCoordinator {
        val lifecycleStateMap = ConcurrentHashMap<String, VaultFileLifecycleState>()
        private val itemMutexes = ConcurrentHashMap<String, Mutex>()
        private val itemRevisions = ConcurrentHashMap<String, Long>()
        private val restoreExclusiveMutex = Mutex()
        private val activeOpsStateMutex = Mutex()
        private var activeItemOperations = 0
        private var restoreDrainSignal: CompletableDeferred<Unit>? = null

        private fun mutexFor(itemId: String): Mutex {
            return itemMutexes[itemId] ?: Mutex().also { candidate ->
                itemMutexes.putIfAbsent(itemId, candidate)
            }.let { itemMutexes[itemId]!! }
        }

        suspend inline fun <T> withItemLock(itemId: String, action: () -> T): T {
            restoreExclusiveMutex.withLock {
                activeOpsStateMutex.withLock {
                    activeItemOperations++
                }
            }
            return try {
                mutexFor(itemId).withLock { action() }
            } finally {
                val signalToComplete = activeOpsStateMutex.withLock {
                    activeItemOperations--
                    if (activeItemOperations == 0) {
                        restoreDrainSignal?.also { restoreDrainSignal = null }
                    } else {
                        null
                    }
                }
                signalToComplete?.complete(Unit)
            }
        }

        suspend fun <T> withRestoreExclusiveLock(action: suspend () -> T): T {
            restoreExclusiveMutex.lock()
            return try {
                val waitSignal = activeOpsStateMutex.withLock {
                    if (activeItemOperations > 0) {
                        CompletableDeferred<Unit>().also { restoreDrainSignal = it }
                    } else {
                        null
                    }
                }
                waitSignal?.await()
                action()
            } finally {
                activeOpsStateMutex.withLock {
                    restoreDrainSignal = null
                }
                restoreExclusiveMutex.unlock()
            }
        }

        fun resetStateForRestore() {
            lifecycleStateMap.clear()
            itemRevisions.keys.forEach { key ->
                itemRevisions[key] = (itemRevisions[key] ?: 0L) + 1L
            }
        }

        fun getRevision(itemId: String): Long = itemRevisions[itemId] ?: 0L

        fun bumpRevision(itemId: String): Long {
            val next = (itemRevisions[itemId] ?: 0L) + 1L
            itemRevisions[itemId] = next
            return next
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private object Api26FileMover {
        fun moveNoOverwrite(sourceFile: File, destFile: File, itemId: String): Result<Unit> {
            return try {
                Files.move(sourceFile.toPath(), destFile.toPath())
                Result.success(Unit)
            } catch (e: FileAlreadyExistsException) {
                Result.failure(
                    StorageError.StorageUnavailable(
                        "Quarantine destination already exists for item $itemId: ${destFile.name}",
                        e
                    )
                )
            } catch (e: Exception) {
                Result.failure(
                    StorageError.StorageUnavailable(
                        "Failed to move payload file for item $itemId to quarantine",
                        e
                    )
                )
            }
        }
    }

    companion object {
        private const val VAULT_ROOT_DIR = "vault"
        private val SUBDIRECTORIES = listOf(
            "images", "videos", "documents", "passwords",
            "notes", "emails", "thumbnails", "trash", "quarantine", "temp"
        )
        private val PAYLOAD_SEARCH_ORDER = listOf(
            "images", "videos", "documents", "passwords",
            "notes", "emails", "temp", "thumbnails", "trash", "quarantine"
        )

        private val vaultCoordinators = ConcurrentHashMap<String, VaultCoordinator>()

        private fun coordinatorFor(vaultRoot: File): VaultCoordinator {
            val key = try {
                vaultRoot.canonicalPath
            } catch (_: IOException) {
                vaultRoot.absolutePath
            }
            return vaultCoordinators[key] ?: VaultCoordinator().also { candidate ->
                vaultCoordinators.putIfAbsent(key, candidate)
            }.let { vaultCoordinators[key]!! }
        }

        private fun computeSha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun computeFileSha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        internal suspend fun <T> withVaultRestoreLock(
            vaultRoot: File,
            action: suspend () -> T
        ): T {
            return coordinatorFor(vaultRoot).withRestoreExclusiveLock(action)
        }

        internal fun resetCoordinatorForVault(vaultRoot: File) {
            coordinatorFor(vaultRoot).resetStateForRestore()
            SUBDIRECTORIES.forEach { sub ->
                File(vaultRoot, sub).apply { if (!exists()) mkdirs() }
            }
        }
    }

    private fun ensureVaultReconciled() {
        RestoreRecoveryManager.ensureReconciledOrThrow(context.applicationContext)
    }

    private val vaultRoot: File by lazy {
        File(context.filesDir, VAULT_ROOT_DIR).apply {
            if (!exists()) mkdirs()
            SUBDIRECTORIES.forEach { sub ->
                File(this, sub).apply { if (!exists()) mkdirs() }
            }
        }
    }

    private val coordinator: VaultCoordinator by lazy {
        coordinatorFor(vaultRoot)
    }

    private val lifecycleStateMap: ConcurrentHashMap<String, VaultFileLifecycleState>
        get() = coordinator.lifecycleStateMap

    private fun findPayloadFile(itemId: String): File? {
        val fileName = "$itemId.enc"
        PAYLOAD_SEARCH_ORDER.forEach { sub ->
            val candidate = File(File(vaultRoot, sub), fileName)
            if (candidate.exists()) return candidate
        }
        return null
    }

    private fun existsLocked(itemId: String): Boolean {
        return findPayloadFile(itemId)?.exists() == true
    }

    private fun getLifecycleStateLocked(itemId: String): VaultFileLifecycleState {
        val payloadFile = findPayloadFile(itemId)
        if (payloadFile == null || !payloadFile.exists()) {
            val cached = lifecycleStateMap[itemId]
            if (cached != null && cached != VaultFileLifecycleState.CREATED && cached != VaultFileLifecycleState.IMPORTED) {
                lifecycleStateMap.remove(itemId)
            }
            return lifecycleStateMap[itemId] ?: VaultFileLifecycleState.CREATED
        }
        return lifecycleStateMap[itemId] ?: when (payloadFile.parentFile?.name) {
            "quarantine" -> VaultFileLifecycleState.QUARANTINED
            "trash" -> VaultFileLifecycleState.TRASHED
            else -> VaultFileLifecycleState.AVAILABLE
        }
    }

    private fun writeEncryptedPayloadLocked(itemId: String, encryptedBytes: ByteArray): Result<Unit> {
        val targetFolder = File(vaultRoot, "temp")
        val tempFile = File(targetFolder, "$itemId.tmp")
        val finalFile = File(targetFolder, "$itemId.enc")
        return try {
            if (!targetFolder.exists()) targetFolder.mkdirs()
            tempFile.writeBytes(encryptedBytes)
            val moved = tempFile.renameTo(finalFile) || (finalFile.delete() && tempFile.renameTo(finalFile))
            if (!moved) {
                finalFile.writeBytes(encryptedBytes)
                tempFile.delete()
            }
            if (!finalFile.exists()) {
                return Result.failure(StorageError.StorageUnavailable("Failed to persist encrypted payload for item $itemId"))
            }
            coordinator.bumpRevision(itemId)
            lifecycleStateMap[itemId] = VaultFileLifecycleState.ENCRYPTED
            Result.success(Unit)
        } catch (e: Exception) {
            tempFile.delete()
            Result.failure(StorageError.StorageUnavailable("Failed to write payload for item $itemId", e))
        }
    }

    private fun readEncryptedPayloadLocked(itemId: String): Result<ByteArray> {
        return try {
            val file = findPayloadFile(itemId) ?: return Result.failure(StorageError.ItemNotFound(itemId))
            Result.success(file.readBytes())
        } catch (e: Exception) {
            Result.failure(StorageError.CorruptedData("Failed to read payload file for item $itemId", e))
        }
    }

    private fun deletePayloadLocked(itemId: String): Result<Unit> {
        return try {
            val file = findPayloadFile(itemId)
            if (file != null && file.exists() && !file.delete()) {
                return Result.failure(StorageError.StorageUnavailable("Failed to delete payload file for item $itemId"))
            }
            coordinator.bumpRevision(itemId)
            lifecycleStateMap.remove(itemId)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(StorageError.StorageUnavailable("Failed to delete payload for item $itemId", e))
        }
    }

    private fun moveRefusingExistingDestination(
        sourceFile: File,
        destFile: File,
        itemId: String
    ): Result<Unit> {
        if (destFile.exists()) {
            return Result.failure(
                StorageError.StorageUnavailable("Quarantine destination already exists for item $itemId: ${destFile.name}")
            )
        }
        val moveAttempt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Api26FileMover.moveNoOverwrite(sourceFile, destFile, itemId)
        } else {
            try {
                if (sourceFile.renameTo(destFile)) {
                    Result.success(Unit)
                } else {
                    Result.failure(StorageError.StorageUnavailable("Failed to move payload file for item $itemId to quarantine"))
                }
            } catch (e: Exception) {
                Result.failure(StorageError.StorageUnavailable("Failed to move payload file for item $itemId to quarantine", e))
            }
        }
        if (moveAttempt.isFailure) return moveAttempt

        if (!destFile.exists() || sourceFile.exists()) {
            return Result.failure(
                StorageError.StorageUnavailable("Quarantine move could not be confirmed on disk for item $itemId")
            )
        }
        return Result.success(Unit)
    }

    private fun updateLifecycleStateLocked(
        itemId: String,
        state: VaultFileLifecycleState
    ): Result<Unit> {
        if (state == VaultFileLifecycleState.RESTORED) {
            val payloadFile = findPayloadFile(itemId)
            if (payloadFile == null || !payloadFile.exists()) {
                return Result.failure(StorageError.ItemNotFound(itemId, "Cannot restore item $itemId: encrypted payload file not found"))
            }
        }
        val currentState = getLifecycleStateLocked(itemId)
        if (!isValidTransition(currentState, state)) {
            return Result.failure(StorageError.InvalidMetadata("Illegal state transition from $currentState to $state for item $itemId"))
        }

        // Relocate payload file on disk according to structural directory rules
        val payloadFile = findPayloadFile(itemId)
        when (state) {
            VaultFileLifecycleState.QUARANTINED -> {
                if (payloadFile == null || !payloadFile.exists()) {
                    return Result.failure(StorageError.ItemNotFound(itemId, "Cannot quarantine item $itemId: encrypted payload file not found"))
                }
                val quarantineDir = File(vaultRoot, "quarantine")
                if ((!quarantineDir.exists() && !quarantineDir.mkdirs()) || !quarantineDir.isDirectory) {
                    return Result.failure(StorageError.StorageUnavailable("Quarantine directory is unavailable for item $itemId"))
                }
                val destFile = File(quarantineDir, payloadFile.name)
                if (payloadFile.canonicalFile != destFile.canonicalFile) {
                    val moveResult = moveRefusingExistingDestination(payloadFile, destFile, itemId)
                    if (moveResult.isFailure) {
                        return moveResult
                    }
                }
                lifecycleStateMap[itemId] = VaultFileLifecycleState.QUARANTINED
            }
            VaultFileLifecycleState.TRASHED -> {
                if (payloadFile == null || !payloadFile.exists()) {
                    return Result.failure(StorageError.ItemNotFound(itemId, "Cannot trash item $itemId: encrypted payload file not found"))
                }
                val trashDir = File(vaultRoot, "trash")
                if ((!trashDir.exists() && !trashDir.mkdirs()) || !trashDir.isDirectory) {
                    return Result.failure(StorageError.StorageUnavailable("Trash directory is unavailable for item $itemId"))
                }
                val destFile = File(trashDir, payloadFile.name)
                if (payloadFile.canonicalFile != destFile.canonicalFile) {
                    val moveResult = moveRefusingExistingDestination(payloadFile, destFile, itemId)
                    if (moveResult.isFailure) {
                        return moveResult
                    }
                }
                lifecycleStateMap[itemId] = VaultFileLifecycleState.TRASHED
            }
            VaultFileLifecycleState.RESTORED -> {
                val trashFile = File(File(vaultRoot, "trash"), "$itemId.enc")
                val quarantineFile = File(File(vaultRoot, "quarantine"), "$itemId.enc")
                val sourceFile = when {
                    trashFile.exists() -> trashFile
                    quarantineFile.exists() -> quarantineFile
                    else -> payloadFile
                }
                if (sourceFile == null || !sourceFile.exists()) {
                    return Result.failure(StorageError.ItemNotFound(itemId, "Cannot restore item $itemId: encrypted payload file not found"))
                }
                val parentName = sourceFile.parentFile?.name
                if (parentName == "trash" || parentName == "quarantine") {
                    val activeDir = File(vaultRoot, "temp")
                    if ((!activeDir.exists() && !activeDir.mkdirs()) || !activeDir.isDirectory) {
                        return Result.failure(StorageError.StorageUnavailable("Active storage directory is unavailable for item $itemId"))
                    }
                    val destFile = File(activeDir, sourceFile.name)
                    if (sourceFile.canonicalFile != destFile.canonicalFile) {
                        val moveResult = moveRefusingExistingDestination(sourceFile, destFile, itemId)
                        if (moveResult.isFailure) {
                            return moveResult
                        }
                    }
                }
                lifecycleStateMap[itemId] = VaultFileLifecycleState.RESTORED
            }
            VaultFileLifecycleState.PERMANENTLY_DELETED -> {
                if (payloadFile != null && payloadFile.exists()) {
                    payloadFile.delete()
                }
                coordinator.bumpRevision(itemId)
                lifecycleStateMap.remove(itemId)
            }
            else -> {
                lifecycleStateMap[itemId] = state
            }
        }

        return Result.success(Unit)
    }

    override suspend fun writeEncryptedPayload(itemId: String, encryptedBytes: ByteArray): Result<Unit> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            writeEncryptedPayloadLocked(itemId, encryptedBytes)
        }
    }

    suspend fun <T> writeEncryptedPayloadStreaming(
        itemId: String,
        writer: suspend (File) -> Result<T>
    ): Result<T> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            val targetFolder = File(vaultRoot, "temp")
            val tempFile = File(targetFolder, "$itemId.tmp")
            val finalFile = File(targetFolder, "$itemId.enc")
            try {
                if (!targetFolder.exists()) targetFolder.mkdirs()
                if (tempFile.exists()) tempFile.delete()

                val writeActionResult = writer(tempFile)
                if (writeActionResult.isFailure) {
                    tempFile.delete()
                    return@withItemLock writeActionResult
                }

                if (!tempFile.exists()) {
                    return@withItemLock Result.failure(
                        StorageError.StorageUnavailable("Streaming write produced no output file for item $itemId")
                    )
                }

                val moved = tempFile.renameTo(finalFile) || (finalFile.delete() && tempFile.renameTo(finalFile))
                if (!moved || !finalFile.exists()) {
                    tempFile.delete()
                    return@withItemLock Result.failure(
                        StorageError.StorageUnavailable("Failed to commit streamed encrypted payload for item $itemId")
                    )
                }

                coordinator.bumpRevision(itemId)
                lifecycleStateMap[itemId] = VaultFileLifecycleState.ENCRYPTED
                writeActionResult
            } catch (e: Exception) {
                tempFile.delete()
                Result.failure(StorageError.StorageUnavailable("Failed streaming payload write for item $itemId", e))
            }
        }
    }

    suspend fun resolvePayloadFileForRead(itemId: String): Result<File> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            val file = findPayloadFile(itemId)
            if (file == null || !file.exists()) {
                Result.failure(StorageError.ItemNotFound(itemId))
            } else {
                Result.success(file)
            }
        }
    }

    override suspend fun readEncryptedPayload(itemId: String): Result<ByteArray> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            readEncryptedPayloadLocked(itemId)
        }
    }

    internal suspend fun readEncryptedPayloadSnapshot(itemId: String): Result<EncryptedPayloadSnapshot> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            try {
                val file = findPayloadFile(itemId) ?: return@withItemLock Result.failure(StorageError.ItemNotFound(itemId))
                val bytes = file.readBytes()
                val ciphertextSha256 = computeSha256Hex(bytes)
                val revision = coordinator.getRevision(itemId)
                val state = getLifecycleStateLocked(itemId)
                Result.success(
                    EncryptedPayloadSnapshot(
                        encryptedBytes = bytes,
                        revision = revision,
                        ciphertextSha256 = ciphertextSha256,
                        lifecycleState = state
                    )
                )
            } catch (e: Exception) {
                Result.failure(StorageError.CorruptedData("Failed to read payload snapshot for item $itemId", e))
            }
        }
    }

    internal suspend fun quarantineIfSnapshotCurrent(
        itemId: String,
        snapshot: EncryptedPayloadSnapshot
    ): Result<Unit> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            val currentRevision = coordinator.getRevision(itemId)
            if (currentRevision != snapshot.revision) {
                return@withItemLock Result.failure(
                    StorageError.IntegrityFailure(
                        "Quarantine aborted for item $itemId: payload changed during verification (stale verification)"
                    )
                )
            }
            val currentFile = findPayloadFile(itemId)
            if (currentFile == null || !currentFile.exists()) {
                return@withItemLock Result.failure(
                    StorageError.ItemNotFound(itemId, "Cannot quarantine item $itemId: encrypted payload file not found")
                )
            }
            val currentCiphertextSha256 = try {
                computeSha256Hex(currentFile.readBytes())
            } catch (e: Exception) {
                return@withItemLock Result.failure(
                    StorageError.StorageUnavailable("Failed to validate current payload before quarantine for item $itemId", e)
                )
            }
            if (currentCiphertextSha256 != snapshot.ciphertextSha256) {
                return@withItemLock Result.failure(
                    StorageError.IntegrityFailure(
                        "Quarantine aborted for item $itemId: on-disk payload changed during verification (stale verification)"
                    )
                )
            }
            updateLifecycleStateLocked(itemId, VaultFileLifecycleState.QUARANTINED)
        }
    }

    internal suspend fun readFileIntegritySnapshot(itemId: String): Result<FileIntegritySnapshot> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            try {
                val file = findPayloadFile(itemId) ?: return@withItemLock Result.failure(StorageError.ItemNotFound(itemId))
                val ciphertextSha256 = computeFileSha256Hex(file)
                val revision = coordinator.getRevision(itemId)
                val state = getLifecycleStateLocked(itemId)
                Result.success(
                    FileIntegritySnapshot(
                        file = file,
                        revision = revision,
                        ciphertextSha256 = ciphertextSha256,
                        lifecycleState = state
                    )
                )
            } catch (e: Exception) {
                Result.failure(StorageError.CorruptedData("Failed to snapshot payload file for item $itemId", e))
            }
        }
    }

    internal suspend fun quarantineIfFileSnapshotCurrent(
        itemId: String,
        snapshot: FileIntegritySnapshot
    ): Result<Unit> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            val currentRevision = coordinator.getRevision(itemId)
            if (currentRevision != snapshot.revision) {
                return@withItemLock Result.failure(
                    StorageError.IntegrityFailure(
                        "Quarantine aborted for item $itemId: payload changed during verification (stale verification)"
                    )
                )
            }
            val currentFile = findPayloadFile(itemId)
            if (currentFile == null || !currentFile.exists()) {
                return@withItemLock Result.failure(
                    StorageError.ItemNotFound(itemId, "Cannot quarantine item $itemId: encrypted payload file not found")
                )
            }
            val currentCiphertextSha256 = try {
                computeFileSha256Hex(currentFile)
            } catch (e: Exception) {
                return@withItemLock Result.failure(
                    StorageError.StorageUnavailable("Failed to validate current payload before quarantine for item $itemId", e)
                )
            }
            if (currentCiphertextSha256 != snapshot.ciphertextSha256) {
                return@withItemLock Result.failure(
                    StorageError.IntegrityFailure(
                        "Quarantine aborted for item $itemId: on-disk payload changed during verification (stale verification)"
                    )
                )
            }
            updateLifecycleStateLocked(itemId, VaultFileLifecycleState.QUARANTINED)
        }
    }

    override suspend fun deletePayload(itemId: String): Result<Unit> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            deletePayloadLocked(itemId)
        }
    }

    override suspend fun exists(itemId: String): Boolean {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            existsLocked(itemId)
        }
    }

    override suspend fun getAvailableSpaceBytes(): Long {
        ensureVaultReconciled()
        return try {
            android.os.StatFs(context.filesDir.absolutePath).availableBytes
        } catch (_: Exception) {
            context.filesDir.freeSpace
        }
    }

    override suspend fun getLifecycleState(itemId: String): VaultFileLifecycleState {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            getLifecycleStateLocked(itemId)
        }
    }

    override suspend fun updateLifecycleState(
        itemId: String,
        state: VaultFileLifecycleState
    ): Result<Unit> {
        ensureVaultReconciled()
        return coordinator.withItemLock(itemId) {
            updateLifecycleStateLocked(itemId, state)
        }
    }

    private fun isValidTransition(
        from: VaultFileLifecycleState,
        to: VaultFileLifecycleState
    ): Boolean {
        if (from == to) return true
        return when (from) {
            VaultFileLifecycleState.CREATED -> to in listOf(VaultFileLifecycleState.IMPORTED, VaultFileLifecycleState.ENCRYPTED)
            VaultFileLifecycleState.IMPORTED -> to in listOf(VaultFileLifecycleState.ENCRYPTED)
            VaultFileLifecycleState.ENCRYPTED -> to in listOf(VaultFileLifecycleState.AVAILABLE, VaultFileLifecycleState.QUARANTINED)
            VaultFileLifecycleState.AVAILABLE -> to in listOf(
                VaultFileLifecycleState.OPENED, VaultFileLifecycleState.MODIFIED,
                VaultFileLifecycleState.EXPORTED, VaultFileLifecycleState.TRASHED,
                VaultFileLifecycleState.MOVED, VaultFileLifecycleState.QUARANTINED,
                VaultFileLifecycleState.LOCKED
            )
            VaultFileLifecycleState.OPENED -> to in listOf(VaultFileLifecycleState.AVAILABLE, VaultFileLifecycleState.MODIFIED, VaultFileLifecycleState.TRASHED, VaultFileLifecycleState.LOCKED)
            VaultFileLifecycleState.MODIFIED -> to in listOf(VaultFileLifecycleState.AVAILABLE, VaultFileLifecycleState.ENCRYPTED, VaultFileLifecycleState.LOCKED)
            VaultFileLifecycleState.EXPORTED -> to in listOf(VaultFileLifecycleState.AVAILABLE, VaultFileLifecycleState.LOCKED)
            VaultFileLifecycleState.MOVED -> to in listOf(VaultFileLifecycleState.AVAILABLE, VaultFileLifecycleState.LOCKED)
            VaultFileLifecycleState.TRASHED -> to in listOf(VaultFileLifecycleState.RESTORED, VaultFileLifecycleState.PERMANENTLY_DELETED)
            VaultFileLifecycleState.RESTORED -> to in listOf(VaultFileLifecycleState.AVAILABLE, VaultFileLifecycleState.LOCKED, VaultFileLifecycleState.QUARANTINED)
            VaultFileLifecycleState.LOCKED -> to in listOf(VaultFileLifecycleState.AVAILABLE, VaultFileLifecycleState.TRASHED, VaultFileLifecycleState.QUARANTINED)
            VaultFileLifecycleState.QUARANTINED -> to in listOf(VaultFileLifecycleState.RESTORED, VaultFileLifecycleState.PERMANENTLY_DELETED)
            VaultFileLifecycleState.PERMANENTLY_DELETED -> false
        }
    }
}
