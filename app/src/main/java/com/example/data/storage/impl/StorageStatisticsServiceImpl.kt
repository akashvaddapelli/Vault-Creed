package com.example.data.storage.impl

import android.content.Context
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.StorageStatisticsService
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.db.VaultLegacyClassifier
import com.example.data.storage.model.CategoryStatistics
import com.example.data.storage.model.VaultStorageStatistics
import java.io.File

/**
 * Implementation of [StorageStatisticsService] aggregating database metadata statistics
 * and actual encrypted payload sizes from vault storage.
 */
class StorageStatisticsServiceImpl(
    private val vaultDao: VaultDao,
    private val context: Context? = null
) : StorageStatisticsService {

    private fun indexPayloadSizes(): Map<String, Long> {
        val appContext = context?.applicationContext ?: return emptyMap()
        val vaultRoot = File(appContext.filesDir, "vault")
        if (!vaultRoot.exists() || !vaultRoot.isDirectory) return emptyMap()

        val result = mutableMapOf<String, Long>()
        vaultRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".enc") && !it.name.endsWith(".thumb.enc") }
            .forEach { file ->
                val itemId = file.name.removeSuffix(".enc")
                if (file.parentFile?.name != "thumbnails") {
                    result.putIfAbsent(itemId, file.length())
                }
            }
        return result
    }

    private fun sizeForEntity(entity: VaultItemEntity, diskSizes: Map<String, Long>): Long {
        return diskSizes[entity.id] ?: entity.sizeBytes.coerceAtLeast(0L)
    }

    override suspend fun getVaultStatistics(): Result<VaultStorageStatistics> {
        return try {
            val allEntities = vaultDao.getAllItemsSync()
            val hasEmailRows = allEntities.any { it.category == VaultCategoryType.EMAILS.name }
            val visibleEntities = allEntities.filterNot {
                VaultLegacyClassifier.isHiddenFromPrimaryVaultViews(it, hasEmailRows)
            }
            val diskSizes = indexPayloadSizes()
            val totalItemCount = visibleEntities.size
            val totalSizeBytes = visibleEntities.sumOf { sizeForEntity(it, diskSizes) }
            val averageSizeBytes = if (totalItemCount > 0) totalSizeBytes / totalItemCount else 0L
            val lastModified = visibleEntities.maxOfOrNull { it.modifiedAt }

            val globalVersionDist = visibleEntities.groupingBy { it.securityProfileVersion }.eachCount()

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
                categoryMap[catName] = computeForCategory(catName, visibleEntities, diskSizes)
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
            val hasEmailRows = allEntities.any { it.category == VaultCategoryType.EMAILS.name }
            val visibleEntities = allEntities.filterNot {
                VaultLegacyClassifier.isHiddenFromPrimaryVaultViews(it, hasEmailRows)
            }
            val diskSizes = indexPayloadSizes()
            Result.success(computeForCategory(categoryName, visibleEntities, diskSizes))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun computeForCategory(
        categoryName: String,
        allEntities: List<VaultItemEntity>,
        diskSizes: Map<String, Long>
    ): CategoryStatistics {
        val activeEntities = allEntities.filter { it.status == VaultItemStatus.ACTIVE.name }
        val filtered = when (categoryName) {
            VaultCategoryType.FAVORITES.name -> activeEntities.filter { it.isFavorite }
            VaultCategoryType.RECENT.name -> activeEntities
                .sortedByDescending { maxOf(it.lastOpenedAt ?: 0L, it.modifiedAt, it.createdAt) }
                .take(10)
            "TRASH" -> allEntities.filter { it.status == VaultItemStatus.TRASHED.name }
            "QUARANTINE" -> allEntities.filter { it.status == "QUARANTINED" }
            else -> activeEntities.filter { it.category == categoryName }
        }

        val count = filtered.size
        val totalBytes = filtered.sumOf { sizeForEntity(it, diskSizes) }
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
