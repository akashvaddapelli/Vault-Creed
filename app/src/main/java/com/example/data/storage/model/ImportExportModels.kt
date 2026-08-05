package com.example.data.storage.model

/**
 * Enumeration of supported media and file import origins.
 */
enum class ImportSource {
    GALLERY,
    CAMERA,
    DOWNLOADS,
    FILES,
    SHARE_SHEET,
    CLIPBOARD,
    BLUETOOTH,
    USB,
    CLOUD_PROVIDERS
}

/**
 * Modes and targets for exporting items from the vault.
 */
enum class ExportDestinationMode {
    TEMPORARY_CACHE,
    PERMANENT_STORAGE,
    SECURE_SHARE_SHEET,
    EXTERNAL_APP
}

data class ExportDestination(
    val mode: ExportDestinationMode,
    val targetUriPath: String? = null,
    val autoCleanupTimeoutMs: Long? = 30_000L // Default 30s temporary cleanup
)

/**
 * Defines retention policy rules for trashed items.
 */
data class TrashRetentionPolicy(
    val autoPurgeEnabled: Boolean = true,
    val retentionDays: Int = 30
)
