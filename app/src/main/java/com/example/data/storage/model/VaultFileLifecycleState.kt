package com.example.data.storage.model

/**
 * Represents the discrete lifecycle stages of a protected file within the vault ecosystem.
 * Used by [com.example.data.storage.contract.StorageService] and telemetry components to track file state transitions.
 */
enum class VaultFileLifecycleState {
    CREATED,
    IMPORTED,
    ENCRYPTED,
    AVAILABLE,
    OPENED,
    MODIFIED,
    EXPORTED,
    MOVED,
    TRASHED,
    RESTORED,
    LOCKED,
    QUARANTINED,
    PERMANENTLY_DELETED
}
