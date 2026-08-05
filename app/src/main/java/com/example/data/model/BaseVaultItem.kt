package com.example.data.model

import java.util.UUID

/**
 * Common Base Metadata Schema for all Level 2 Protected Vault Items.
 * Strictly adheres to AGENTS.md Data Model Rules:
 * - Unique UUID per item
 * - Single category assignment
 * - Common shared metadata schema across all categories
 * - Metadata-only indexing capability without exposing plaintext content
 */
data class BaseVaultItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val displayName: String = title,
    val category: VaultCategoryType,
    val createdAt: Long = System.currentTimeMillis(),
    val modifiedAt: Long = System.currentTimeMillis(),
    val isFavorite: Boolean = false,
    val tags: List<VaultTag> = emptyList(),
    val sizeBytes: Long = 0L,
    val encryptionVersion: Int = 1, // AES-256-GCM hardware-backed keystore
    val status: VaultItemStatus = VaultItemStatus.ACTIVE,
    val version: Int = 1,
    val notes: String = "",
    val description: String? = null
) {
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
