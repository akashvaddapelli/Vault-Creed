package com.example.data.storage.contract

import com.example.data.model.VaultCategoryType

/**
 * Placeholder metadata info model for media items discovered by scanner.
 */
data class DiscoveredMediaInfo(
    val sourceUriPath: String,
    val mimeType: String,
    val estimatedSizeBytes: Long,
    val suggestedCategory: VaultCategoryType
)

/**
 * Contract for scanning device media sources for candidate import items.
 */
interface MediaScannerService {
    suspend fun scanSource(category: VaultCategoryType): List<DiscoveredMediaInfo>
    suspend fun verifySourceAccessibility(sourceUriPath: String): Boolean
}
