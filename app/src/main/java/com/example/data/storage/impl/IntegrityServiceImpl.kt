package com.example.data.storage.impl

import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.IntegrityService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.model.IntegrityCheckResult
import com.example.data.storage.model.IntegrityVerificationState
import com.example.data.storage.model.QuarantineResult
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.data.vault.video.ChunkedVideoCrypto
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Locale

/**
 * Implementation of [IntegrityService] handling checksum generation, payload validation, corruption detection,
 * and quarantine routing for damaged or tampered vault assets.
 */
class IntegrityServiceImpl(
    private val storageService: StorageService,
    private val metadataService: MetadataService,
    private val encryptionService: EncryptionService = EncryptionServiceImpl(),
    private val digestProvider: (String) -> MessageDigest = { MessageDigest.getInstance(it) }
) : IntegrityService {

    companion object {
        const val CANONICAL_SHA256 = "SHA-256"
        private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

        /**
         * Enforces a single approved SHA-256 policy. Trims and normalizes case,
         * maps SHA256 -> SHA-256, and rejects all other digest algorithms.
         */
        fun normalizeAlgorithm(algorithm: String): String? {
            return when (algorithm.trim().uppercase(Locale.ROOT)) {
                CANONICAL_SHA256, "SHA256" -> CANONICAL_SHA256
                else -> null
            }
        }
    }

    private fun isSupportedAlgorithm(algorithm: String): Boolean {
        return normalizeAlgorithm(algorithm) != null
    }

    private fun isValidExpectedChecksum(checksum: String?, algorithm: String): Boolean {
        normalizeAlgorithm(algorithm) ?: return false
        if (checksum.isNullOrBlank()) return false
        return SHA256_HEX_REGEX.matches(checksum.trim())
    }

    override fun calculateChecksum(data: ByteArray, algorithm: String): String {
        val canonicalAlgorithm = normalizeAlgorithm(algorithm)
            ?: throw NoSuchAlgorithmException("Unsupported checksum algorithm: '$algorithm'. Only $CANONICAL_SHA256 is permitted.")
        val digest = digestProvider(canonicalAlgorithm)
        val hash = digest.digest(data)
        return hash.joinToString("") { "%02x".format(it) }
    }

    override fun validateIntegrity(
        data: ByteArray,
        expectedChecksum: String,
        algorithm: String
    ): Boolean {
        val canonicalAlgorithm = normalizeAlgorithm(algorithm) ?: return false
        if (!isValidExpectedChecksum(expectedChecksum, canonicalAlgorithm)) return false
        return try {
            val computed = calculateChecksum(data, canonicalAlgorithm)
            computed.equals(expectedChecksum.trim(), ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    override suspend fun checkIntegrity(itemId: String): IntegrityCheckResult {
        return try {
            val metadataResult = metadataService.getMetadata(itemId)
            val metadata = metadataResult.getOrNull()
            if (metadata == null) {
                val err = metadataResult.exceptionOrNull() ?: StorageError.ItemNotFound(itemId)
                val state = if (err is StorageError.ItemNotFound) {
                    IntegrityVerificationState.FILE_UNAVAILABLE
                } else {
                    IntegrityVerificationState.VERIFICATION_FAILED
                }
                return IntegrityCheckResult(
                    state = state,
                    digestMismatchDetected = false,
                    quarantineResult = QuarantineResult.NOT_NEEDED,
                    failureError = err
                )
            }

            val rawAlgorithm = metadata.checksumAlgorithm
            val canonicalAlgorithm = normalizeAlgorithm(rawAlgorithm)
                ?: return IntegrityCheckResult(
                    state = IntegrityVerificationState.UNVERIFIABLE,
                    digestMismatchDetected = false,
                    quarantineResult = QuarantineResult.NOT_NEEDED,
                    failureError = StorageError.InvalidMetadata("Unsupported checksum algorithm for item $itemId: '$rawAlgorithm'")
                )

            val expectedChecksum = metadata.checksum
            if (expectedChecksum.isNullOrBlank()) {
                return IntegrityCheckResult(
                    state = IntegrityVerificationState.UNVERIFIABLE,
                    digestMismatchDetected = false,
                    quarantineResult = QuarantineResult.NOT_NEEDED,
                    failureError = StorageError.InvalidMetadata("Item $itemId has no recorded checksum to verify")
                )
            }

            val trimmedChecksum = expectedChecksum.trim()
            if (!isValidExpectedChecksum(trimmedChecksum, canonicalAlgorithm)) {
                return IntegrityCheckResult(
                    state = IntegrityVerificationState.UNVERIFIABLE,
                    digestMismatchDetected = false,
                    quarantineResult = QuarantineResult.NOT_NEEDED,
                    failureError = StorageError.InvalidMetadata("Item $itemId has malformed $canonicalAlgorithm checksum: '$expectedChecksum'")
                )
            }

            val storageImpl = storageService as? StorageServiceImpl
            val fileProbe = storageImpl?.resolvePayloadFileForRead(itemId)?.getOrNull()
            if (storageImpl != null && fileProbe != null && ChunkedVideoCrypto.isV2File(fileProbe)) {
                val fileSnapResult = storageImpl.readFileIntegritySnapshot(itemId)
                val fileSnap = fileSnapResult.getOrNull() ?: run {
                    val err = fileSnapResult.exceptionOrNull() ?: StorageError.ItemNotFound(itemId)
                    val state = if (err is StorageError.ItemNotFound) {
                        IntegrityVerificationState.FILE_UNAVAILABLE
                    } else {
                        IntegrityVerificationState.VERIFICATION_FAILED
                    }
                    return IntegrityCheckResult(
                        state = state,
                        digestMismatchDetected = false,
                        quarantineResult = QuarantineResult.NOT_NEEDED,
                        failureError = err
                    )
                }

                val verifyResult = ChunkedVideoCrypto.verifyAndHashV2File(
                    file = fileSnap.file,
                    fileId = itemId,
                    encryptionService = encryptionService,
                    algorithm = canonicalAlgorithm
                )
                val computedChecksum = verifyResult.getOrElse { err ->
                    return IntegrityCheckResult(
                        state = IntegrityVerificationState.VERIFICATION_FAILED,
                        digestMismatchDetected = false,
                        quarantineResult = QuarantineResult.NOT_NEEDED,
                        failureError = StorageError.CorruptedData(
                            "Chunked decryption failure during integrity check for item $itemId",
                            err
                        )
                    )
                }

                if (!SHA256_HEX_REGEX.matches(computedChecksum)) {
                    return IntegrityCheckResult(
                        state = IntegrityVerificationState.VERIFICATION_FAILED,
                        digestMismatchDetected = false,
                        quarantineResult = QuarantineResult.NOT_NEEDED,
                        failureError = StorageError.CorruptedData(
                            "Checksum computation produced invalid digest format during integrity check for item $itemId"
                        )
                    )
                }

                if (computedChecksum.equals(trimmedChecksum, ignoreCase = true)) {
                    return IntegrityCheckResult(
                        state = IntegrityVerificationState.VERIFIED,
                        digestMismatchDetected = false,
                        quarantineResult = QuarantineResult.NOT_NEEDED
                    )
                } else {
                    val latestMetadata = metadataService.getMetadata(itemId).getOrNull()
                    val metadataStillMatches = latestMetadata != null &&
                        latestMetadata.checksum?.trim()?.equals(trimmedChecksum, ignoreCase = true) == true &&
                        normalizeAlgorithm(latestMetadata.checksumAlgorithm) == canonicalAlgorithm

                    val quarantineOp = if (!metadataStillMatches) {
                        Result.failure(
                            StorageError.IntegrityFailure(
                                "Quarantine aborted for item $itemId: metadata changed during verification (stale verification)"
                            )
                        )
                    } else {
                        storageImpl.quarantineIfFileSnapshotCurrent(itemId, fileSnap)
                    }

                    return if (quarantineOp.isSuccess) {
                        IntegrityCheckResult(
                            state = IntegrityVerificationState.CORRUPTED,
                            digestMismatchDetected = true,
                            quarantineResult = QuarantineResult.QUARANTINED
                        )
                    } else {
                        val qErr = quarantineOp.exceptionOrNull()
                            ?: StorageError.StorageUnavailable("Quarantine transition failed for item $itemId")
                        IntegrityCheckResult(
                            state = IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED,
                            digestMismatchDetected = true,
                            quarantineResult = QuarantineResult.FAILED,
                            quarantineError = qErr,
                            failureError = StorageError.IntegrityFailure(
                                "Checksum mismatch detected for item $itemId, but quarantine failed: ${qErr.message}",
                                qErr
                            )
                        )
                    }
                }
            }

            val snapshot: StorageServiceImpl.EncryptedPayloadSnapshot?
            val encryptedBytes: ByteArray
            if (storageImpl != null) {
                val snapshotResult = storageImpl.readEncryptedPayloadSnapshot(itemId)
                val loadedSnapshot = snapshotResult.getOrNull()
                if (loadedSnapshot == null) {
                    val err = snapshotResult.exceptionOrNull() ?: StorageError.ItemNotFound(itemId)
                    val state = if (err is StorageError.ItemNotFound) {
                        IntegrityVerificationState.FILE_UNAVAILABLE
                    } else {
                        IntegrityVerificationState.VERIFICATION_FAILED
                    }
                    return IntegrityCheckResult(
                        state = state,
                        digestMismatchDetected = false,
                        quarantineResult = QuarantineResult.NOT_NEEDED,
                        failureError = err
                    )
                }
                snapshot = loadedSnapshot
                encryptedBytes = loadedSnapshot.encryptedBytes
            } else {
                val payloadResult = storageService.readEncryptedPayload(itemId)
                val loadedBytes = payloadResult.getOrNull()
                if (loadedBytes == null) {
                    val err = payloadResult.exceptionOrNull() ?: StorageError.ItemNotFound(itemId)
                    val state = if (err is StorageError.ItemNotFound) {
                        IntegrityVerificationState.FILE_UNAVAILABLE
                    } else {
                        IntegrityVerificationState.VERIFICATION_FAILED
                    }
                    return IntegrityCheckResult(
                        state = state,
                        digestMismatchDetected = false,
                        quarantineResult = QuarantineResult.NOT_NEEDED,
                        failureError = err
                    )
                }
                snapshot = null
                encryptedBytes = loadedBytes
            }

            val decryptResult = encryptionService.decrypt(encryptedBytes)
            if (decryptResult.isFailure) {
                return IntegrityCheckResult(
                    state = IntegrityVerificationState.VERIFICATION_FAILED,
                    digestMismatchDetected = false,
                    quarantineResult = QuarantineResult.NOT_NEEDED,
                    failureError = StorageError.CorruptedData(
                        "Decryption failure during integrity check for item $itemId",
                        decryptResult.exceptionOrNull()
                    )
                )
            }

            val decryptedBytes = decryptResult.getOrThrow()
            val computedChecksum = try {
                calculateChecksum(decryptedBytes, canonicalAlgorithm)
            } catch (e: Exception) {
                return IntegrityCheckResult(
                    state = IntegrityVerificationState.VERIFICATION_FAILED,
                    digestMismatchDetected = false,
                    quarantineResult = QuarantineResult.NOT_NEEDED,
                    failureError = StorageError.CorruptedData(
                        "Checksum computation failed during integrity check for item $itemId",
                        e
                    )
                )
            } finally {
                decryptedBytes.fill(0)
            }

            if (!SHA256_HEX_REGEX.matches(computedChecksum)) {
                return IntegrityCheckResult(
                    state = IntegrityVerificationState.VERIFICATION_FAILED,
                    digestMismatchDetected = false,
                    quarantineResult = QuarantineResult.NOT_NEEDED,
                    failureError = StorageError.CorruptedData(
                        "Checksum computation produced invalid digest format during integrity check for item $itemId"
                    )
                )
            }

            val isValid = computedChecksum.equals(trimmedChecksum, ignoreCase = true)

            if (isValid) {
                IntegrityCheckResult(
                    state = IntegrityVerificationState.VERIFIED,
                    digestMismatchDetected = false,
                    quarantineResult = QuarantineResult.NOT_NEEDED
                )
            } else {
                // Re-check metadata freshness so stale metadata cannot quarantine a newly saved payload
                val latestMetadata = metadataService.getMetadata(itemId).getOrNull()
                val metadataStillMatches = latestMetadata != null &&
                    latestMetadata.checksum?.trim()?.equals(trimmedChecksum, ignoreCase = true) == true &&
                    normalizeAlgorithm(latestMetadata.checksumAlgorithm) == canonicalAlgorithm

                val quarantineOp = if (!metadataStillMatches) {
                    Result.failure(
                        StorageError.IntegrityFailure(
                            "Quarantine aborted for item $itemId: metadata changed during verification (stale verification)"
                        )
                    )
                } else if (storageImpl != null && snapshot != null) {
                    storageImpl.quarantineIfSnapshotCurrent(itemId, snapshot)
                } else {
                    storageService.updateLifecycleState(itemId, VaultFileLifecycleState.QUARANTINED)
                }

                if (quarantineOp.isSuccess) {
                    IntegrityCheckResult(
                        state = IntegrityVerificationState.CORRUPTED,
                        digestMismatchDetected = true,
                        quarantineResult = QuarantineResult.QUARANTINED
                    )
                } else {
                    val qErr = quarantineOp.exceptionOrNull()
                        ?: StorageError.StorageUnavailable("Quarantine transition failed for item $itemId")
                    IntegrityCheckResult(
                        state = IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED,
                        digestMismatchDetected = true,
                        quarantineResult = QuarantineResult.FAILED,
                        quarantineError = qErr,
                        failureError = StorageError.IntegrityFailure(
                            "Checksum mismatch detected for item $itemId, but quarantine failed: ${qErr.message}",
                            qErr
                        )
                    )
                }
            }
        } catch (e: NoSuchAlgorithmException) {
            IntegrityCheckResult(
                state = IntegrityVerificationState.UNVERIFIABLE,
                digestMismatchDetected = false,
                quarantineResult = QuarantineResult.NOT_NEEDED,
                failureError = StorageError.InvalidMetadata("Unsupported checksum algorithm for item $itemId", e)
            )
        } catch (e: Exception) {
            IntegrityCheckResult(
                state = IntegrityVerificationState.VERIFICATION_FAILED,
                digestMismatchDetected = false,
                quarantineResult = QuarantineResult.NOT_NEEDED,
                failureError = StorageError.CorruptedData("Corruption detection check failed for item $itemId", e)
            )
        }
    }

    override suspend fun detectCorruption(itemId: String): Result<Boolean> {
        val outcome = checkIntegrity(itemId)
        return when (outcome.state) {
            IntegrityVerificationState.VERIFIED -> Result.success(false)
            IntegrityVerificationState.CORRUPTED -> Result.success(true)
            IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED -> Result.failure(
                outcome.failureError ?: StorageError.IntegrityFailure(
                    "Checksum mismatch detected for item $itemId, but quarantine failed.",
                    outcome.quarantineError
                )
            )
            else -> Result.failure(
                outcome.failureError ?: StorageError.CorruptedData("Corruption detection check failed for item $itemId")
            )
        }
    }

    override suspend fun verifyIntegrity(itemId: String): IntegrityVerificationState {
        return checkIntegrity(itemId).state
    }

    override suspend fun attemptRecovery(itemId: String): Result<Boolean> {
        return try {
            // Attempt state restoration from Quarantine to Available
            val state = storageService.getLifecycleState(itemId)
            if (state == VaultFileLifecycleState.QUARANTINED) {
                val transition = storageService.updateLifecycleState(itemId, VaultFileLifecycleState.RESTORED)
                if (transition.isSuccess) Result.success(true) else Result.failure(transition.exceptionOrNull() ?: Exception("Recovery transition failed"))
            } else {
                Result.success(false)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
