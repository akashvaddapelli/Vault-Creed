package com.example.data.storage.model

/**
 * Explicit domain representation of payload integrity verification outcomes.
 */
enum class IntegrityVerificationState {
    /** Checksum successfully matched vault record. */
    VERIFIED,
    /** Valid checksum was calculated, genuinely mismatched, and payload was quarantined. */
    CORRUPTED,
    /** Valid checksum was calculated and genuinely mismatched, but quarantine move failed. */
    CORRUPTED_QUARANTINE_FAILED,
    /** Missing, empty, malformed, or unsupported checksum metadata. */
    UNVERIFIABLE,
    /** Decryption or another verification operation failed (e.g. key lock, cipher error). */
    VERIFICATION_FAILED,
    /** Payload file is missing from sandbox storage. */
    FILE_UNAVAILABLE
}

/**
 * Outcome of the quarantine filesystem transition when corruption is detected.
 */
enum class QuarantineResult {
    /** No corruption detected or verification did not reach quarantine stage. */
    NOT_NEEDED,
    /** Encrypted payload was successfully relocated to quarantine. */
    QUARANTINED,
    /** Quarantine transition or filesystem relocation failed; file remains unmoved. */
    FAILED
}

/**
 * Structured integrity verification outcome separating verified digest mismatch from quarantine result.
 */
data class IntegrityCheckResult(
    val state: IntegrityVerificationState,
    val digestMismatchDetected: Boolean,
    val quarantineResult: QuarantineResult,
    val quarantineError: Throwable? = null,
    val failureError: Throwable? = null
)
