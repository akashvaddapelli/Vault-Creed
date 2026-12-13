package com.example.data.storage.impl

import android.content.Context
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.StorageHealthService
import com.example.data.storage.db.VaultDao
import com.example.data.storage.model.StorageHealthMetrics
import com.example.data.storage.model.StorageHealthStatus
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.ui.settings.RestoreRecoveryManager
import com.example.ui.settings.StartupRecoveryBlockedException
import java.io.File

/**
 * Implementation of [StorageHealthService] providing internal health monitoring for the vault engine.
 * Calculates directory sizes, metadata records, device storage capacity, and quarantine/corruption status.
 */
class StorageHealthServiceImpl(
    private val context: Context,
    private val vaultDao: VaultDao
) : StorageHealthService {

    private val vaultRoot: File by lazy {
        File(context.filesDir, "vault").apply { if (!exists()) mkdirs() }
    }

    private fun getDirectorySizeBytes(dirName: String): Long {
        val dir = File(vaultRoot, dirName)
        if (!dir.exists() || !dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.map { it.length() }.sum()
    }

    private fun getCacheDirectorySizeBytes(): Long {
        val exportCache = File(context.cacheDir, "vault_exports")
        val rootCache = context.cacheDir
        var size = 0L
        if (exportCache.exists()) {
            size += exportCache.walkTopDown().filter { it.isFile }.map { it.length() }.sum()
        }
        return size
    }

    override suspend fun getStorageHealthMetrics(): Result<StorageHealthMetrics> {
        return try {
            RestoreRecoveryManager.ensureReconciledOrThrow(context.applicationContext)
            val allEntities = vaultDao.getAllItemsSync()
            val activeEntities = allEntities.filter { it.status == VaultItemStatus.ACTIVE.name }
            val trashedEntities = allEntities.filter { it.status == VaultItemStatus.TRASHED.name }
            val quarantinedEntities = allEntities.filter { it.status == VaultFileLifecycleState.QUARANTINED.name }

            val totalEncryptedItems = activeEntities.size
            val totalMetadataRecords = allEntities.size

            val totalEncryptedStorageSize = getDirectorySizeBytes("images") +
                    getDirectorySizeBytes("videos") +
                    getDirectorySizeBytes("documents") +
                    getDirectorySizeBytes("passwords") +
                    getDirectorySizeBytes("notes") +
                    getDirectorySizeBytes("emails")

            val trashSize = getDirectorySizeBytes("trash")
            val quarantineSize = getDirectorySizeBytes("quarantine")
            val tempUsage = getDirectorySizeBytes("temp")
            val cacheUsage = getCacheDirectorySizeBytes()

            val availableSpace = context.filesDir.freeSpace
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
                    healthStatus = status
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
