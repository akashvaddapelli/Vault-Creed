package com.example.data.storage.impl

import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.db.SensitiveMetadataCrypto
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultEntityMapper
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.db.VaultLegacyClassifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Implementation of [MetadataService] backed by Room Database.
 * Room manages ONLY Level 2 protected item metadata schema, tag associations, and metadata-only search indexing.
 */
class MetadataServiceImpl(
    private val vaultDao: VaultDao,
    private val encryptionService: EncryptionService = EncryptionServiceImpl()
) : MetadataService {

    internal fun getEncryptionService(): EncryptionService = encryptionService

    private suspend fun preparePayloadForStorage(payload: VaultItemPayload): VaultItemPayload {
        return when (payload) {
            is VaultItemPayload.Password -> {
                SensitiveMetadataCrypto.preparePasswordPayloadForStorage(payload, encryptionService)
                    .getOrElse { payload }
            }
            is VaultItemPayload.Email -> {
                SensitiveMetadataCrypto.prepareEmailPayloadForStorage(payload, encryptionService)
                    .getOrElse { payload }
            }
            else -> payload
        }
    }

    internal suspend fun hydratePayload(payload: VaultItemPayload): VaultItemPayload {
        return when (payload) {
            is VaultItemPayload.Password -> SensitiveMetadataCrypto.hydratePasswordPayload(payload, encryptionService)
            is VaultItemPayload.Email -> SensitiveMetadataCrypto.hydrateEmailPayload(payload, encryptionService)
            else -> payload
        }
    }

    internal suspend fun toDecryptedPayloadDomain(entity: VaultItemEntity): VaultItemPayload {
        return hydratePayload(VaultEntityMapper.toPayloadDomain(entity))
    }

    override suspend fun getMetadata(itemId: String): Result<BaseVaultItem?> {
        return try {
            val entity = vaultDao.getItemById(itemId)
            Result.success(entity?.let { VaultEntityMapper.toDomain(it) })
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getAllMetadata(): Result<List<BaseVaultItem>> {
        return try {
            val entities = vaultDao.getAllItemsSync()
            Result.success(entities.map { VaultEntityMapper.toDomain(it) })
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
            val securedPayload = preparePayloadForStorage(payload)
            val entity = VaultEntityMapper.toEntity(securedPayload.metadata, securedPayload)
            vaultDao.insertOrUpdateItem(entity)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getPayload(itemId: String): Result<VaultItemPayload?> {
        return try {
            val entity = vaultDao.getItemById(itemId)
            Result.success(entity?.let { toDecryptedPayloadDomain(it) })
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun getAllPayloads(): List<VaultItemPayload> {
        return try {
            val allEntities = vaultDao.getAllItemsSync()
            allEntities.map { toDecryptedPayloadDomain(it) }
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
            val securedPayload = preparePayloadForStorage(updatedPayload)
            val entity = VaultEntityMapper.toEntity(securedPayload.metadata, securedPayload)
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
        return when (category) {
            VaultCategoryType.FAVORITES -> {
                vaultDao.getFavoriteItems().map { list ->
                    val hasEmailRows = list.any { it.category == VaultCategoryType.EMAILS.name }
                    list.filterNot { VaultLegacyClassifier.isHiddenFromPrimaryVaultViews(it, hasEmailRows) }
                        .map { VaultEntityMapper.toDomain(it) }
                }
            }
            VaultCategoryType.RECENT -> {
                vaultDao.getItemsByStatus(VaultItemStatus.ACTIVE.name).map { list ->
                    val hasEmailRows = list.any { it.category == VaultCategoryType.EMAILS.name }
                    list.filterNot { VaultLegacyClassifier.isHiddenFromPrimaryVaultViews(it, hasEmailRows) }
                        .map { VaultEntityMapper.toDomain(it) }
                }
            }
            VaultCategoryType.EMAIL_ATTACHMENT -> {
                vaultDao.getItemsByCategory(category.name).map { list ->
                    list.map { VaultEntityMapper.toDomain(it) }
                }
            }
            VaultCategoryType.NOTES -> {
                vaultDao.getItemsByCategory(category.name).map { list ->
                    list.map { VaultEntityMapper.toDomain(it) }
                        .filterNot { VaultLegacyClassifier.isNoteVersionSnapshot(it) }
                }
            }
            VaultCategoryType.DOCUMENTS -> {
                vaultDao.getItemsByCategory(category.name).map { list ->
                    list.map { VaultEntityMapper.toDomain(it) }
                        .filterNot { VaultLegacyClassifier.isEmailAttachment(it) }
                }
            }
            else -> {
                vaultDao.getItemsByCategory(category.name).map { list ->
                    list.map { VaultEntityMapper.toDomain(it) }
                        .filterNot { VaultLegacyClassifier.isNoteVersionSnapshot(it) }
                }
            }
        }
    }

    override suspend fun searchMetadata(query: String): List<BaseVaultItem> {
        if (query.isBlank()) return emptyList()
        val allEntities = vaultDao.getAllItemsSync()
        val hasEmailRows = allEntities.any { it.category == VaultCategoryType.EMAILS.name }

        val activeById = mutableMapOf<String, BaseVaultItem>()
        val results = linkedMapOf<String, BaseVaultItem>()
        val matchingAttachmentParentIds = mutableSetOf<String>()

        allEntities.forEach { entity ->
            if (VaultLegacyClassifier.isNoteVersionSnapshot(entity)) return@forEach
            val domain = VaultEntityMapper.toDomain(entity)
            if (VaultLegacyClassifier.isEmailAttachment(entity, hasEmailRows)) {
                if (domain.matchesMetadataQuery(query)) {
                    domain.parentEmailId?.takeIf { it.isNotBlank() }?.let { matchingAttachmentParentIds.add(it) }
                }
                return@forEach
            }
            if (domain.status == VaultItemStatus.ACTIVE) {
                activeById[domain.id] = domain
                if (domain.matchesMetadataQuery(query)) {
                    results[domain.id] = domain
                }
            }
        }

        matchingAttachmentParentIds.forEach { parentId ->
            activeById[parentId]?.let { parentEmail ->
                results.putIfAbsent(parentEmail.id, parentEmail)
            }
        }

        return results.values.toList()
    }
}
