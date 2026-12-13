package com.example.data.storage.impl

import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.contract.TrashService
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultEntityMapper
import com.example.data.storage.model.TrashRetentionPolicy
import com.example.data.storage.model.VaultFileLifecycleState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Implementation of [TrashService] managing soft-deletion lifecycle, restore operations,
 * permanent purging, and scheduled retention policy enforcement.
 */
class TrashServiceImpl(
    private val vaultDao: VaultDao,
    private val metadataService: MetadataService,
    private val storageService: StorageService
) : TrashService {

    override suspend fun moveToTrash(itemId: String): Result<Unit> {
        return try {
            val storageResult = storageService.updateLifecycleState(itemId, VaultFileLifecycleState.TRASHED)
            if (storageResult.isFailure) {
                return storageResult
            }
            val metaResult = metadataService.updateMetadata(itemId) { item ->
                item.copy(status = VaultItemStatus.TRASHED, modifiedAt = System.currentTimeMillis())
            }
            if (metaResult.isFailure) {
                return Result.failure(metaResult.exceptionOrNull() ?: com.example.data.storage.model.StorageError.InvalidMetadata("Failed to update metadata"))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun restoreFromTrash(itemId: String): Result<Unit> {
        return try {
            val storageResult = storageService.updateLifecycleState(itemId, VaultFileLifecycleState.RESTORED)
            if (storageResult.isFailure) {
                return storageResult
            }
            val metaResult = metadataService.updateMetadata(itemId) { item ->
                item.copy(status = VaultItemStatus.ACTIVE, modifiedAt = System.currentTimeMillis())
            }
            if (metaResult.isFailure) {
                return Result.failure(metaResult.exceptionOrNull() ?: com.example.data.storage.model.StorageError.InvalidMetadata("Failed to update metadata"))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun permanentlyDelete(itemId: String): Result<Unit> {
        return try {
            metadataService.deleteMetadata(itemId)
            storageService.deletePayload(itemId)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun emptyTrash(): Result<Int> {
        return try {
            val trashedEntities = vaultDao.getAllItemsSync().filter { it.status == VaultItemStatus.TRASHED.name }
            var purgedCount = 0
            trashedEntities.forEach { entity ->
                metadataService.deleteMetadata(entity.id)
                storageService.deletePayload(entity.id)
                purgedCount++
            }
            Result.success(purgedCount)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun observeTrashedItems(): Flow<List<BaseVaultItem>> {
        return vaultDao.getItemsByStatus(VaultItemStatus.TRASHED.name).map { list ->
            list.map { VaultEntityMapper.toDomain(it) }
        }
    }

    override suspend fun applyRetentionPolicy(policy: TrashRetentionPolicy): Result<Int> {
        if (!policy.autoPurgeEnabled) return Result.success(0)
        return try {
            val now = System.currentTimeMillis()
            val cutoffMillis = now - (policy.retentionDays * 24L * 60L * 60L * 1000L)
            val trashedEntities = vaultDao.getAllItemsSync().filter {
                it.status == VaultItemStatus.TRASHED.name && it.modifiedAt < cutoffMillis
            }

            var purgedCount = 0
            trashedEntities.forEach { entity ->
                metadataService.deleteMetadata(entity.id)
                storageService.deletePayload(entity.id)
                purgedCount++
            }
            Result.success(purgedCount)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
