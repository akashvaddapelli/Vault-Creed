package com.example.data.storage.contract

/**
 * Interface contract for payload checksum validation, tamper detection, and recovery.
 */
interface IntegrityService {
    fun calculateChecksum(data: ByteArray, algorithm: String = "SHA-256"): String
    fun validateIntegrity(data: ByteArray, expectedChecksum: String, algorithm: String = "SHA-256"): Boolean
    suspend fun detectCorruption(itemId: String): Result<Boolean>
    suspend fun attemptRecovery(itemId: String): Result<Boolean>
}
