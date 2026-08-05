package com.example.data.storage.contract

import com.example.data.storage.model.VaultFileLifecycleState

/**
 * Interface contract for low-level storage I/O and capacity checks.
 */
interface StorageService {
    suspend fun writeEncryptedPayload(itemId: String, encryptedBytes: ByteArray): Result<Unit>
    suspend fun readEncryptedPayload(itemId: String): Result<ByteArray>
    suspend fun deletePayload(itemId: String): Result<Unit>
    suspend fun exists(itemId: String): Boolean
    suspend fun getAvailableSpaceBytes(): Long
    suspend fun getLifecycleState(itemId: String): VaultFileLifecycleState
    suspend fun updateLifecycleState(itemId: String, state: VaultFileLifecycleState): Result<Unit>
}
