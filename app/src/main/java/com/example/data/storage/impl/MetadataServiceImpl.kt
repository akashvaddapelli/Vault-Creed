package com.example.data.storage.impl

import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultEntityMapper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Implementation of [MetadataService] backed by Room Database.
 * Room manages ONLY Level 2 protected item metadata schema, tag associations, and metadata-only search indexing.
 */
class MetadataServiceImpl(
    private val vaultDao: VaultDao
) : MetadataService {

    override suspend fun getMetadata(itemId: String): Result<BaseVaultItem?> {
        return try {
            val entity = vaultDao.getItemById(itemId)
            Result.success(entity?.let { VaultEntityMapper.toDomain(it) })
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun saveMetadata(metadata: BaseVaultItem): Result<Unit> {
        return try {
            val entity = VaultEntityMapper.toEntity(metadata)
            vaultDao.insertOrUpdateItem(entity)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun saveMetadataWithPayload(payload: VaultItemPayload): Result<Unit> {
        return try {
            val entity = VaultEntityMapper.toEntity(payload.metadata, payload)
            vaultDao.insertOrUpdateItem(entity)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getPayload(itemId: String): Result<VaultItemPayload?> {
        return try {
            val entity = vaultDao.getItemById(itemId)
            Result.success(entity?.let { VaultEntityMapper.toPayloadDomain(it) })
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getAllPayloads(): List<VaultItemPayload> {
        return try {
            val allEntities = vaultDao.getAllItemsSync()
            allEntities.map { VaultEntityMapper.toPayloadDomain(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun updateMetadata(itemId: String, transform: (BaseVaultItem) -> BaseVaultItem): Result<Unit> {
        return try {
            val existing = vaultDao.getItemById(itemId) ?: return Result.failure(Exception("Item $itemId not found"))
            val existingPayload = VaultEntityMapper.toPayloadDomain(existing)
            val updatedMetadata = transform(existingPayload.metadata)
            val updatedPayload = when (existingPayload) {
                is VaultItemPayload.Image -> existingPayload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Video -> existingPayload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Document -> existingPayload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Password -> existingPayload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Note -> existingPayload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Email -> existingPayload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Generic -> existingPayload.copy(metadata = updatedMetadata)
            }
            val entity = VaultEntityMapper.toEntity(updatedPayload.metadata, updatedPayload)
            vaultDao.insertOrUpdateItem(entity)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun deleteMetadata(itemId: String): Result<Unit> {
        return try {
            vaultDao.deleteItemById(itemId)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun observeMetadataByCategory(category: VaultCategoryType): Flow<List<BaseVaultItem>> {
        return if (category == VaultCategoryType.FAVORITES) {
            vaultDao.getFavoriteItems().map { list -> list.map { VaultEntityMapper.toDomain(it) } }
        } else if (category == VaultCategoryType.RECENT) {
            vaultDao.getItemsByStatus(VaultItemStatus.ACTIVE.name).map { list -> list.map { VaultEntityMapper.toDomain(it) } }
        } else {
            vaultDao.getItemsByCategory(category.name).map { list -> list.map { VaultEntityMapper.toDomain(it) } }
        }
    }

    override suspend fun searchMetadata(query: String): List<BaseVaultItem> {
        if (query.isBlank()) return emptyList()
        val allEntities = vaultDao.getAllItemsSync()
        return allEntities
            .map { VaultEntityMapper.toDomain(it) }
            .filter { it.matchesMetadataQuery(query) }
    }
}
