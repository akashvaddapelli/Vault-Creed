package com.example.data.storage.impl

import com.example.data.storage.contract.IntegrityService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import java.security.MessageDigest

/**
 * Implementation of [IntegrityService] handling checksum generation, payload validation, corruption detection,
 * and quarantine routing for damaged or tampered vault assets.
 */
class IntegrityServiceImpl(
    private val storageService: StorageService,
    private val metadataService: MetadataService
) : IntegrityService {

    override fun calculateChecksum(data: ByteArray, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        val hash = digest.digest(data)
        return hash.joinToString("") { "%02x".format(it) }
    }

    override fun validateIntegrity(
        data: ByteArray,
        expectedChecksum: String,
        algorithm: String
    ): Boolean {
        if (expectedChecksum.isBlank()) return true
        val computed = calculateChecksum(data, algorithm)
        return computed.equals(expectedChecksum, ignoreCase = true)
    }

    override suspend fun detectCorruption(itemId: String): Result<Boolean> {
        return try {
            val metadataResult = metadataService.getMetadata(itemId)
            val metadata = metadataResult.getOrNull() ?: return Result.failure(StorageError.ItemNotFound(itemId))

            val payloadResult = storageService.readEncryptedPayload(itemId)
            val payloadBytes = payloadResult.getOrNull() ?: return Result.failure(StorageError.ItemNotFound(itemId))

            val expectedChecksum = metadata.checksum
            if (expectedChecksum == null || expectedChecksum.trim().isEmpty()) {
                return Result.success(false) // No checksum recorded
            }

            val isValid = validateIntegrity(payloadBytes, expectedChecksum, metadata.checksumAlgorithm)
            if (!isValid) {
                // Route item to Quarantine
                storageService.updateLifecycleState(itemId, VaultFileLifecycleState.QUARANTINED)
            }
            Result.success(!isValid)
        } catch (e: Exception) {
            Result.failure(StorageError.CorruptedData("Corruption detection check failed for item $itemId", e))
        }
    }

    override suspend fun attemptRecovery(itemId: String): Result<Boolean> {
        return try {
            // Attempt state restoration from Quarantine to Available
            val state = storageService.getLifecycleState(itemId)
            if (state == VaultFileLifecycleState.QUARANTINED) {
                storageService.updateLifecycleState(itemId, VaultFileLifecycleState.RESTORED)
                Result.success(true)
            } else {
                Result.success(false)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun String?.isNull_or_blank(): Boolean = this == null || this.trim().isEmpty()
}
