package com.example.data.storage.impl

import android.content.Context
import android.os.StatFs
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.StorageHealthService
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultLegacyClassifier
import com.example.data.storage.model.StorageHealthMetrics
import com.example.data.storage.model.StorageHealthStatus
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.ui.settings.RestoreRecoveryManager
import com.example.ui.settings.StartupRecoveryBlockedException
import com.example.ui.vault.document.DocumentPreviewTempManager
import java.io.File

/**
 * Implementation of [StorageHealthService] providing internal health monitoring for the vault engine.
 * Calculates directory sizes from the real vault/ and cache locations, metadata records,
 * per-category totals from database records, device storage capacity via [StatFs], and quarantine status.
 */
class StorageHealthServiceImpl(
    private val context: Context,
    private val vaultDao: VaultDao
) : StorageHealthService {

    private val vaultRoot: File by lazy {
        File(context.filesDir, "vault").apply { if (!exists()) mkdirs() }
    }

    private fun sumDirectoryFiles(dir: File): Long {
        if (!dir.exists() || !dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun getDirectorySizeBytes(dirName: String): Long {
        return sumDirectoryFiles(File(vaultRoot, dirName))
    }

    override suspend fun getStorageHealthMetrics(): Result<StorageHealthMetrics> {
        return try {
            RestoreRecoveryManager.ensureReconciledOrThrow(context.applicationContext)
            val allEntities = vaultDao.getAllItemsSync()
            val hasEmailRows = allEntities.any { it.category == VaultCategoryType.EMAILS.name }
            val visibleEntities = allEntities.filterNot {
                VaultLegacyClassifier.isHiddenFromPrimaryVaultViews(it, hasEmailRows)
            }
            val activeEntities = visibleEntities.filter { it.status == VaultItemStatus.ACTIVE.name }
            val quarantinedEntities = visibleEntities.filter { it.status == VaultFileLifecycleState.QUARANTINED.name }
            val allDbIds = allEntities.map { it.id }.toSet()

            // Index actual encrypted payload files across vault/ (including vault/temp/, trash/, quarantine/, and legacy subdirs)
            val payloadFilesById = mutableMapOf<String, File>()
            val diskActiveItemIds = mutableSetOf<String>()
            if (vaultRoot.exists() && vaultRoot.isDirectory) {
                vaultRoot.walkTopDown()
                    .filter { it.isFile && it.name.endsWith(".enc") && !it.name.endsWith(".thumb.enc") }
                    .forEach { file ->
                        val itemId = file.name.removeSuffix(".enc")
                        val parentName = file.parentFile?.name
                        if (parentName != "thumbnails") {
                            payloadFilesById.putIfAbsent(itemId, file)
                            if (parentName != "trash" && parentName != "quarantine") {
                                diskActiveItemIds.add(itemId)
                            }
                        }
                    }
            }

            val unindexedDiskActiveCount = diskActiveItemIds.count { it !in allDbIds }
            val totalEncryptedItems = activeEntities.size + unindexedDiskActiveCount
            val totalMetadataRecords = visibleEntities.size

            val trashSize = getDirectorySizeBytes("trash")
            val quarantineSize = getDirectorySizeBytes("quarantine")
            val tempUsage = getDirectorySizeBytes("temp")
            val thumbnailsSize = getDirectorySizeBytes("thumbnails")
            val vaultFilesTotalSize = sumDirectoryFiles(vaultRoot)

            val unbackedDbSizeBytes = allEntities.sumOf { entity ->
                if (payloadFilesById.containsKey(entity.id)) 0L else entity.sizeBytes.coerceAtLeast(0L)
            }
            val totalEncryptedStorageSize = vaultFilesTotalSize + unbackedDbSizeBytes

            // Per-category totals taken strictly from each item's DB category column (not folder names)
            val categoryTotals = mutableMapOf<String, Long>()
            activeEntities.forEach { entity ->
                val itemBytes = payloadFilesById[entity.id]?.length() ?: entity.sizeBytes.coerceAtLeast(0L)
                categoryTotals[entity.category] = (categoryTotals[entity.category] ?: 0L) + itemBytes
            }

            val thumbnailTempSize = sumDirectoryFiles(File(context.cacheDir, ThumbnailServiceImpl.THUMBNAIL_TEMP_DIR_NAME))
            val previewTempSize = sumDirectoryFiles(File(context.cacheDir, DocumentPreviewTempManager.PREVIEW_TEMP_DIR_NAME))
            val exportCacheSize = sumDirectoryFiles(File(context.cacheDir, "vault_exports"))
            val cacheUsage = thumbnailTempSize + previewTempSize + exportCacheSize

            val (availableSpace, totalDeviceSpace) = try {
                val statFs = StatFs(context.filesDir.absolutePath)
                if (statFs.totalBytes > 0L) {
                    statFs.availableBytes to statFs.totalBytes
                } else {
                    context.filesDir.freeSpace to context.filesDir.totalSpace
                }
            } catch (_: Exception) {
                context.filesDir.freeSpace to context.filesDir.totalSpace
            }
            val estimatedCapacity = availableSpace

            val corruptedItemsCount = quarantinedEntities.size
            val integrityFailuresCount = corruptedItemsCount

            val status = when {
                corruptedItemsCount > 5 || availableSpace < 100 * 1024 * 1024L -> StorageHealthStatus.CRITICAL
                corruptedItemsCount > 0 || availableSpace < 500 * 1024 * 1024L -> StorageHealthStatus.WARNING
                availableSpace < 2 * 1024 * 1024 * 1024L -> StorageHealthStatus.HEALTHY
                else -> StorageHealthStatus.EXCELLENT
            }

            Result.success(
                StorageHealthMetrics(
                    totalEncryptedItems = totalEncryptedItems,
                    totalEncryptedStorageSizeBytes = totalEncryptedStorageSize,
                    totalMetadataRecords = totalMetadataRecords,
                    trashSizeBytes = trashSize,
                    quarantineSizeBytes = quarantineSize,
                    temporaryStorageUsageBytes = tempUsage,
                    cacheUsageBytes = cacheUsage,
                    availableDeviceStorageBytes = availableSpace,
                    estimatedRemainingVaultCapacityBytes = estimatedCapacity,
                    integrityFailuresCount = integrityFailuresCount,
                    corruptedItemsCount = corruptedItemsCount,
                    healthStatus = status,
                    totalDeviceStorageBytes = totalDeviceSpace,
                    thumbnailTempSizeBytes = thumbnailTempSize,
                    thumbnailsStorageSizeBytes = thumbnailsSize,
                    categoryStorageBytes = categoryTotals
                )
            )
        } catch (e: StartupRecoveryBlockedException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun performHealthCheck(): Result<StorageHealthMetrics> {
        return getStorageHealthMetrics()
    }
}
