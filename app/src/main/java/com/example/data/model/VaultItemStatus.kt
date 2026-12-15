package com.example.data.model

import java.util.UUID

/**
 * Encapsulates lifecycle status for protected items in the vault.
 */
enum class VaultItemStatus {
    ACTIVE,
    ARCHIVED,
    TRASHED,
    PENDING_SYNC,
    VERSION_SNAPSHOT
}

/**
 * Reusable Tag model for organizing and filtering vault items.
 */
data class VaultTag(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val colorHex: String = "#3B82F6",
    val iconName: String? = null,
    val sortOrder: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)
