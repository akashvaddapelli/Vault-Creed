package com.example.data.storage.impl

import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.IntegrityService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.contract.StorageService
import com.example.data.storage.contract.TrashService
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.StorageEvent
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.data.vault.video.ChunkedVideoCrypto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Production implementation of [StorageRepository] domain coordinator.
 * Integrates MetadataService, StorageService, EncryptionService, IntegrityService, TrashService,
 * and broadcasts reactive [StorageEvent] instances.
 */
class StorageRepositoryImpl(
    private val metadataService: MetadataService,
    private val storageService: StorageService,
    private val encryptionService: EncryptionService,
    private val integrityService: IntegrityService,
    private val trashService: TrashService,
    private val auditLogService: com.example.data.storage.contract.AuditLogService? = null,
    private val onItemSaved: (suspend (BaseVaultItem) -> Unit)? = null
) : StorageRepository {

    private val _events = MutableSharedFlow<StorageEvent>(extraBufferCapacity = 64)

    override suspend fun saveItem(
        payload: VaultItemPayload,
        rawBytes: ByteArray
    ): Result<BaseVaultItem> {
        return try {
            val item = payload.metadata
            val rawAlgorithm = item.checksumAlgorithm
            val algorithm = if (rawAlgorithm.isBlank()) {
                IntegrityServiceImpl.CANONICAL_SHA256
            } else {
                IntegrityServiceImpl.normalizeAlgorithm(rawAlgorithm)
                    ?: return Result.failure(
                        StorageError.InvalidMetadata(
                            "Unsupported checksum algorithm '$rawAlgorithm'. Only ${IntegrityServiceImpl.CANONICAL_SHA256} is permitted."
                        )
                    )
            }
            val checksum = integrityService.calculateChecksum(rawBytes, algorithm)
            val updatedMetadata = item.copy(
                checksum = checksum,
                checksumAlgorithm = algorithm,
                sizeBytes = rawBytes.size.toLong(),
                securityProfileVersion = encryptionService.getSecurityProfileVersion()
            )

            val encryptResult = encryptionService.encrypt(rawBytes)
            val encryptedBytes = encryptResult.getOrElse {
                return Result.failure(StorageError.CorruptedData("Encryption failed", it))
            }

            val writeResult = storageService.writeEncryptedPayload(item.id, encryptedBytes)
            if (writeResult.isFailure) {
                return Result.failure(StorageError.StorageUnavailable("Payload write failed"))
            }

            storageService.updateLifecycleState(item.id, VaultFileLifecycleState.AVAILABLE)

            val updatedPayload = when (payload) {
                is VaultItemPayload.Image -> payload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Video -> payload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Document -> payload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Password -> payload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Note -> payload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Email -> payload.copy(metadata = updatedMetadata)
                is VaultItemPayload.Generic -> payload.copy(metadata = updatedMetadata)
            }

            val metaImpl = metadataService as? MetadataServiceImpl
            val saveMetaResult = if (metaImpl != null) {
                metaImpl.saveMetadataWithPayload(updatedPayload)
            } else {
                metadataService.saveMetadata(updatedMetadata)
            }

            if (saveMetaResult.isSuccess &&
                updatedMetadata.status == VaultItemStatus.ACTIVE &&
                !updatedMetadata.isVersionSnapshot
            ) {
                onItemSaved?.invoke(updatedMetadata)
            }

            _events.tryEmit(StorageEvent.Imported(item.id, item.category, updatedMetadata.sizeBytes))
            Result.success(updatedMetadata)
        } catch (e: Exception) {
            Result.failure(StorageError.StorageUnavailable("Failed to save item", e))
        }
    }

    override suspend fun getItemPayload(itemId: String): Result<VaultItemPayload> {
        return try {
            val metaImpl = metadataService as? MetadataServiceImpl
            val payload = metaImpl?.getPayload(itemId)?.getOrNull()
            if (payload != null) {
                Result.success(payload)
            } else {
                val metadata = metadataService.getMetadata(itemId).getOrNull()
                    ?: return Result.failure(StorageError.ItemNotFound(itemId))
                Result.success(VaultItemPayload.Generic(metadata))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getItemRawBytes(itemId: String): Result<ByteArray> {
        return try {
            val encryptedBytesResult = storageService.readEncryptedPayload(itemId)
            val encryptedBytes = encryptedBytesResult.getOrElse {
                return Result.failure(StorageError.ItemNotFound(itemId))
            }

            val decryptResult = if (ChunkedVideoCrypto.isV2Magic(encryptedBytes)) {
                ChunkedVideoCrypto.decryptV2BytesToByteArray(encryptedBytes, itemId, encryptionService)
            } else {
                encryptionService.decrypt(encryptedBytes)
            }
            val decryptedBytes = decryptResult.getOrElse {
                return Result.failure(StorageError.CorruptedData("Decryption failure", it))
            }

            _events.tryEmit(StorageEvent.Opened(itemId, VaultCategoryType.CUSTOM))
            Result.success(decryptedBytes)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun deleteItem(itemId: String): Result<Unit> {
        return try {
            val metadata = metadataService.getMetadata(itemId).getOrNull()
            trashService.moveToTrash(itemId)
            if (metadata != null) {
                _events.tryEmit(StorageEvent.Trashed(itemId, metadata.category))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun observeItemsByCategory(category: VaultCategoryType): Flow<List<BaseVaultItem>> {
        return metadataService.observeMetadataByCategory(category)
    }

    override fun observeStorageEvents(): Flow<StorageEvent> {
        return _events.asSharedFlow()
    }
}
