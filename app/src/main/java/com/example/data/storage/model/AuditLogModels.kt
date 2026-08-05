package com.example.data.storage.model

enum class AuditEventType {
    VAULT_UNLOCKED,
    VAULT_LOCKED,
    TOTP_SUCCESS,
    TOTP_FAILURE,
    VAULT_PIN_SUCCESS,
    VAULT_PIN_FAILURE,
    ITEM_IMPORTED,
    ITEM_EXPORTED,
    ITEM_DELETED,
    ITEM_RESTORED,
    ITEM_QUARANTINED,
    INTEGRITY_FAILURE,
    STORAGE_CORRUPTION_DETECTED,
    MANUAL_PURGE,
    RECOVERY_CODE_USAGE,
    IMAGE_VIEWED,
    IMAGE_CLOSED,
    CORRUPTED_IMAGE_DETECTED,
    VIEW_SESSION_STARTED,
    VIEW_SESSION_ENDED
}

enum class AuditLogSeverity {
    INFO,
    WARNING,
    ERROR,
    CRITICAL
}

data class AuditLog(
    val id: String,
    val timestamp: Long,
    val eventType: AuditEventType,
    val description: String,
    val actorId: String = "SYSTEM",
    val severity: AuditLogSeverity = AuditLogSeverity.INFO,
    val metadataJson: String? = null
)
