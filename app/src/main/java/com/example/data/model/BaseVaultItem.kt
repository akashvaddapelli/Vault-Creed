package com.example.data.model

import java.util.UUID

/**
 * Common Base Metadata Schema for all Level 2 Protected Vault Items.
 * Strictly adheres to AGENTS.md Data Model Rules:
 * - Unique UUID per item
 * - Single category assignment
 * - Common shared metadata schema across all categories
 * - Metadata-only indexing capability without exposing plaintext content
 * - Extensible fields for integrity, security profiles, multi-user audit, thumbnails, activity tracking, and access control.
 */
data class BaseVaultItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val displayName: String = title,
    val category: VaultCategoryType,
    val createdAt: Long = System.currentTimeMillis(),
    val modifiedAt: Long = System.currentTimeMillis(),
    val isFavorite: Boolean = false,
    val isPinned: Boolean = false,
    val tags: List<VaultTag> = emptyList(),
    val sizeBytes: Long = 0L,
    
    // Security & Keystore Versioning
    val securityProfileVersion: Int = 1, // Hardware-backed Keystore & AES-256 profile version
    val status: VaultItemStatus = VaultItemStatus.ACTIVE,
    val version: Int = 1,
    val notes: String = "",
    val description: String? = null,

    // Ownership & Multi-user Audit
    val ownerId: String = "local_owner",
    val createdBy: String = "local_user",
    val lastModifiedBy: String = "local_user",

    // Integrity Metadata (Metadata only, no payload hashes computed at data model layer)
    val checksum: String? = null,
    val checksumAlgorithm: String = "SHA-256",

    // Thumbnail Metadata
    val hasThumbnail: Boolean = false,
    val thumbnailVersion: Int = 1,

    // Activity Metadata
    val lastOpenedAt: Long? = null,
    val lastViewedAt: Long? = null,
    val lastExportedAt: Long? = null,

    // Access Control & Permissions
    val permissions: List<VaultPermission> = listOf(VaultPermission.OWNER),

    // Internal hierarchical & lifecycle linkage (metadata-only)
    val isVersionSnapshot: Boolean = false,
    val parentNoteId: String? = null,
    val parentEmailId: String? = null,

    // Remote Web Vault sync & retention metadata
    val driveFileId: String? = null,
    val deletedAt: Long? = null,
    val driveTrashed: Boolean = false
) {
    /**
     * Backward-compatibility accessor for legacy encryptionVersion references.
     */
    val encryptionVersion: Int get() = securityProfileVersion

    /**
     * Metadata-Only Search Indexing Helper:
     * Evaluates if item metadata matches a query string without decrypting content payloads.
     */
    fun matchesMetadataQuery(query: String): Boolean {
        if (query.isBlank()) return true
        val q = query.trim().lowercase()
        return title.lowercase().contains(q) ||
               displayName.lowercase().contains(q) ||
               category.displayName.lowercase().contains(q) ||
               notes.lowercase().contains(q) ||
               (description?.lowercase()?.contains(q) == true) ||
               tags.any { it.name.lowercase().contains(q) }
    }
}
