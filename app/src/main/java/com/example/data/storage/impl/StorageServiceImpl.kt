package com.example.data.storage.impl

import android.content.Context
import com.example.data.storage.contract.StorageService
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import java.io.File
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

    companion object {
        private const val VAULT_ROOT_DIR = "vault"
        private val SUBDIRECTORIES = listOf(
            "images", "videos", "documents", "passwords",
            "notes", "emails", "thumbnails", "trash", "quarantine", "temp"
        )
    }

    private val vaultRoot: File by lazy {
        File(context.filesDir, VAULT_ROOT_DIR).apply {
            if (!exists()) mkdirs()
            SUBDIRECTORIES.forEach { sub ->
                File(this, sub).apply { if (!exists()) mkdirs() }
            }
        }
    }

    private val lifecycleStateMap = ConcurrentHashMap<String, VaultFileLifecycleState>()

    private fun findPayloadFile(itemId: String): File? {
        val fileName = "$itemId.enc"
        SUBDIRECTORIES.forEach { sub ->
            val candidate = File(File(vaultRoot, sub), fileName)
            if (candidate.exists()) return candidate
        }
        return null
    }

    override suspend fun writeEncryptedPayload(itemId: String, encryptedBytes: ByteArray): Result<Unit> {
        return try {
            val tempFile = File(File(vaultRoot, "temp"), "$itemId.tmp")
            val targetFolder = File(vaultRoot, "temp")
            val finalFile = File(targetFolder, "$itemId.enc")

            tempFile.writeBytes(encryptedBytes)
            if (tempFile.renameTo(finalFile) || (finalFile.delete() && tempFile.renameTo(finalFile))) {
                lifecycleStateMap[itemId] = VaultFileLifecycleState.ENCRYPTED
                Result.success(Unit)
            } else {
                finalFile.writeBytes(encryptedBytes)
                tempFile.delete()
                lifecycleStateMap[itemId] = VaultFileLifecycleState.ENCRYPTED
                Result.success(Unit)
            }
        } catch (e: Exception) {
            Result.failure(StorageError.StorageUnavailable("Failed to write payload for item $itemId", e))
        }
    }

    override suspend fun readEncryptedPayload(itemId: String): Result<ByteArray> {
        return try {
            val file = findPayloadFile(itemId) ?: return Result.failure(StorageError.ItemNotFound(itemId))
            Result.success(file.readBytes())
        } catch (e: Exception) {
            Result.failure(StorageError.CorruptedData("Failed to read payload file for item $itemId", e))
        }
    }

    override suspend fun deletePayload(itemId: String): Result<Unit> {
        return try {
            val file = findPayloadFile(itemId)
            if (file != null && file.exists()) {
                file.delete()
            }
            lifecycleStateMap.remove(itemId)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(StorageError.StorageUnavailable("Failed to delete payload for item $itemId", e))
        }
    }

    override suspend fun exists(itemId: String): Boolean {
        return findPayloadFile(itemId)?.exists() == true
    }

    override suspend fun getAvailableSpaceBytes(): Long {
        return context.filesDir.freeSpace
    }

    override suspend fun getLifecycleState(itemId: String): VaultFileLifecycleState {
        return lifecycleStateMap[itemId] ?: if (exists(itemId)) VaultFileLifecycleState.AVAILABLE else VaultFileLifecycleState.CREATED
    }

    override suspend fun updateLifecycleState(
        itemId: String,
        state: VaultFileLifecycleState
    ): Result<Unit> {
        val currentState = getLifecycleState(itemId)
        if (!isValidTransition(currentState, state)) {
            return Result.failure(StorageError.InvalidMetadata("Illegal state transition from $currentState to $state for item $itemId"))
        }

        lifecycleStateMap[itemId] = state

        // Relocate payload file on disk according to structural directory rules
        val payloadFile = findPayloadFile(itemId)
        if (payloadFile != null && payloadFile.exists()) {
            when (state) {
                VaultFileLifecycleState.TRASHED -> {
                    val trashDir = File(vaultRoot, "trash")
                    payloadFile.renameTo(File(trashDir, payloadFile.name))
                }
                VaultFileLifecycleState.QUARANTINED -> {
                    val quarantineDir = File(vaultRoot, "quarantine")
                    payloadFile.renameTo(File(quarantineDir, payloadFile.name))
                }
                VaultFileLifecycleState.PERMANENTLY_DELETED -> {
                    payloadFile.delete()
                    lifecycleStateMap.remove(itemId)
                }
                else -> {}
            }
        }

        return Result.success(Unit)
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
            VaultFileLifecycleState.RESTORED -> to in listOf(VaultFileLifecycleState.AVAILABLE, VaultFileLifecycleState.LOCKED)
            VaultFileLifecycleState.LOCKED -> to in listOf(VaultFileLifecycleState.AVAILABLE, VaultFileLifecycleState.TRASHED, VaultFileLifecycleState.QUARANTINED)
            VaultFileLifecycleState.QUARANTINED -> to in listOf(VaultFileLifecycleState.RESTORED, VaultFileLifecycleState.PERMANENTLY_DELETED)
            VaultFileLifecycleState.PERMANENTLY_DELETED -> false
        }
    }
}
