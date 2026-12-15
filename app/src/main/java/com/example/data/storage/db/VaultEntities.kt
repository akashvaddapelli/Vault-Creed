package com.example.data.storage.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room Entity representation of protected vault item metadata index.
 * STRICT MANDATE: Room stores ONLY metadata required to manage encrypted items.
 * Binary payloads, decrypted data, passwords, note bodies, and keys are NEVER stored in Room.
 */
@Entity(tableName = "vault_items")
data class VaultItemEntity(
    @PrimaryKey val id: String,
    val title: String,
    val displayName: String,
    val category: String, // VaultCategoryType name
    val createdAt: Long,
    val modifiedAt: Long,
    val isFavorite: Boolean,
    val isPinned: Boolean,
    val sizeBytes: Long,
    val securityProfileVersion: Int,
    val status: String, // VaultItemStatus name
    val version: Int,
    val notes: String,
    val description: String?,
    val ownerId: String,
    val createdBy: String,
    val lastModifiedBy: String,
    val checksum: String?,
    val checksumAlgorithm: String,
    val hasThumbnail: Boolean,
    val thumbnailVersion: Int,
    val lastOpenedAt: Long?,
    val lastViewedAt: Long?,
    val lastExportedAt: Long?,
    val tagsJson: String, // JSON array of tags
    val permissionsJson: String, // JSON array of VaultPermission
    val payloadType: String,
    val payloadMetadataJson: String // Category-specific non-sensitive metadata schema
)

@Entity(tableName = "vault_tags")
data class TagEntity(
    @PrimaryKey val id: String,
    val name: String,
    val colorHex: String,
    val iconName: String?,
    val sortOrder: Int,
    val createdAt: Long
)

@Entity(tableName = "recent_activities")
data class RecentActivityEntity(
    @PrimaryKey val id: String,
    val itemId: String,
    val itemTitle: String,
    val category: String,
    val timestamp: Long,
    val accessType: String
)

@Entity(tableName = "security_audit_logs")
data class AuditLogEntity(
    @PrimaryKey val id: String,
    val timestamp: Long,
    val eventType: String,
    val description: String,
    val actorId: String,
    val severity: String,
    val metadataJson: String?
)

@Entity(
    tableName = "webvault_sync_jobs",
    indices = [
        Index(value = ["itemId"]),
        Index(value = ["status"])
    ]
)
data class WebVaultSyncJobEntity(
    @PrimaryKey val id: String,
    val itemId: String,
    val driveFileId: String?,
    val operation: String,
    val status: String,
    val indexUpdated: Int = 0,
    val attempts: Int = 0,
    val lastError: String? = null,
    val createdAt: Long,
    val updatedAt: Long
)

