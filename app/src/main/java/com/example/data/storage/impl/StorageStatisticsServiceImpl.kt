package com.example.data.storage.impl

import com.example.data.model.VaultCategoryType
import com.example.data.storage.contract.StorageStatisticsService
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.model.CategoryStatistics
import com.example.data.storage.model.VaultStorageStatistics

/**
 * Implementation of [StorageStatisticsService] aggregating database metadata statistics.
 */
class StorageStatisticsServiceImpl(
    private val vaultDao: VaultDao
) : StorageStatisticsService {

    override suspend fun getVaultStatistics(): Result<VaultStorageStatistics> {
        return try {
            val allEntities = vaultDao.getAllItemsSync()
            val totalItemCount = allEntities.size
            val totalSizeBytes = allEntities.sumOf { it.sizeBytes }
            val averageSizeBytes = if (totalItemCount > 0) totalSizeBytes / totalItemCount else 0L
            val lastModified = allEntities.maxOfOrNull { it.modifiedAt }

            val globalVersionDist = allEntities.groupingBy { it.securityProfileVersion }.eachCount()

            val categoriesToCompute = listOf(
                VaultCategoryType.IMAGES.name,
                VaultCategoryType.VIDEOS.name,
                VaultCategoryType.DOCUMENTS.name,
                VaultCategoryType.PASSWORDS.name,
                VaultCategoryType.NOTES.name,
                VaultCategoryType.EMAILS.name,
                VaultCategoryType.FAVORITES.name,
                VaultCategoryType.RECENT.name,
                "TRASH",
                "QUARANTINE"
            )

            val categoryMap = mutableMapOf<String, CategoryStatistics>()
            categoriesToCompute.forEach { catName ->
                categoryMap[catName] = computeForCategory(catName, allEntities)
            }

            Result.success(
                VaultStorageStatistics(
                    totalItemCount = totalItemCount,
                    totalSizeBytes = totalSizeBytes,
                    averageItemSizeBytes = averageSizeBytes,
                    lastModifiedTimestamp = lastModified,
                    categoryBreakdown = categoryMap,
                    globalEncryptionProfileVersionDistribution = globalVersionDist
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getCategoryStatistics(categoryName: String): Result<CategoryStatistics> {
        return try {
            val allEntities = vaultDao.getAllItemsSync()
            Result.success(computeForCategory(categoryName, allEntities))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun computeForCategory(
        categoryName: String,
        allEntities: List<VaultItemEntity>
    ): CategoryStatistics {
        val filtered = when (categoryName) {
            VaultCategoryType.FAVORITES.name -> allEntities.filter { it.isFavorite }
            VaultCategoryType.RECENT.name -> allEntities.sortedByDescending { it.modifiedAt }.take(20)
            "TRASH" -> allEntities.filter { it.status == "TRASHED" }
            "QUARANTINE" -> allEntities.filter { it.status == "QUARANTINED" }
            else -> allEntities.filter { it.category == categoryName }
        }

        val count = filtered.size
        val totalBytes = filtered.sumOf { it.sizeBytes }
        val avgBytes = if (count > 0) totalBytes / count else 0L
        val lastMod = filtered.maxOfOrNull { it.modifiedAt }
        val versionDist = filtered.groupingBy { it.securityProfileVersion }.eachCount()

        return CategoryStatistics(
            categoryName = categoryName,
            itemCount = count,
            totalSizeBytes = totalBytes,
            averageSizeBytes = avgBytes,
            lastModifiedTimestamp = lastMod,
            encryptionProfileVersionDistribution = versionDist
        )
    }
}
