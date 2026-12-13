package com.example.data.storage.contract

import com.example.data.storage.model.IntegrityCheckResult
import com.example.data.storage.model.IntegrityVerificationState

/**
 * Interface contract for payload checksum validation, tamper detection, and recovery.
 */
interface IntegrityService {
    fun calculateChecksum(data: ByteArray, algorithm: String = "SHA-256"): String
    fun validateIntegrity(data: ByteArray, expectedChecksum: String, algorithm: String = "SHA-256"): Boolean
    suspend fun detectCorruption(itemId: String): Result<Boolean>
    suspend fun attemptRecovery(itemId: String): Result<Boolean>
    suspend fun verifyIntegrity(itemId: String): IntegrityVerificationState
    suspend fun checkIntegrity(itemId: String): IntegrityCheckResult
}
