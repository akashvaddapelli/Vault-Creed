package com.example.data.storage.contract

import com.example.data.storage.model.CategoryStatistics
import com.example.data.storage.model.VaultStorageStatistics

/**
 * Service contract for querying vault statistics across categories
 * (Images, Videos, Documents, Passwords, Notes, Emails, Favorites, Recent, Trash, Quarantine).
 */
interface StorageStatisticsService {
    suspend fun getVaultStatistics(): Result<VaultStorageStatistics>
    suspend fun getCategoryStatistics(categoryName: String): Result<CategoryStatistics>
}
