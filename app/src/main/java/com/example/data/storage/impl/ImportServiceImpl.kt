package com.example.data.storage.impl

import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.ImportService
import com.example.data.storage.contract.IntegrityService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.model.ImportSource
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import java.io.File
import java.util.UUID

/**
 * Implementation of [ImportService] orchestrating secure file ingestion into the vault sandbox.
 * Operations:
 * 1. Validates external file accessibility and size.
 * 2. Computes unencrypted payload SHA-256 checksum via [IntegrityService].
 * 3. Encrypts payload via hardware/software Keystore AES-256 [EncryptionService].
 * 4. Writes encrypted payload to `vault/` directory via [StorageService].
 * 5. Saves metadata index entry to Room database via [MetadataService].
 */
class ImportServiceImpl(
    private val encryptionService: EncryptionService,
    private val storageService: StorageService,
    private val metadataService: MetadataService,
    private val integrityService: IntegrityService,
    private val webVaultSyncCoordinator: com.example.data.webvault.WebVaultSyncCoordinator? = null
) : ImportService {

    override suspend fun importFromSource(
        source: ImportSource,
        sourceUriPath: String,
        targetCategory: VaultCategoryType,
        customTitle: String?
    ): Result<BaseVaultItem> {
        return try {
            val sourceFile = File(sourceUriPath)
            if (!sourceFile.exists() || !sourceFile.canRead()) {
                return Result.failure(StorageError.ImportFailed("Source path '$sourceUriPath' does not exist or is unreadable."))
            }

            val rawBytes = sourceFile.readBytes()
            val checksum = integrityService.calculateChecksum(rawBytes, "SHA-256")
            val itemId = UUID.randomUUID().toString()
            val title = customTitle ?: sourceFile.name

            val baseMetadata = BaseVaultItem(
                id = itemId,
                title = title,
                displayName = title,
                category = targetCategory,
                createdAt = System.currentTimeMillis(),
                modifiedAt = System.currentTimeMillis(),
                sizeBytes = sourceFile.length(),
                checksum = checksum,
                checksumAlgorithm = "SHA-256",
                securityProfileVersion = encryptionService.getSecurityProfileVersion(),
                status = VaultItemStatus.ACTIVE
            )

            // Encrypt raw payload
            val encryptResult = encryptionService.encrypt(rawBytes)
            val encryptedBytes = encryptResult.getOrElse {
                return Result.failure(StorageError.ImportFailed("Encryption failed during import", it))
            }

            // Write encrypted file to vault sandbox
            val writeResult = storageService.writeEncryptedPayload(itemId, encryptedBytes)
            if (writeResult.isFailure) {
                return Result.failure(StorageError.ImportFailed("Storage write failed during import", writeResult.exceptionOrNull()))
            }

            storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

            // Construct payload & save metadata in Room DB
            val genericPayload = VaultItemPayload.Generic(metadata = baseMetadata)
            val saveMetaResult = (metadataService as MetadataServiceImpl).saveMetadataWithPayload(genericPayload)
            if (saveMetaResult.isFailure) {
                storageService.deletePayload(itemId)
                return Result.failure(StorageError.ImportFailed("Metadata save failed during import", saveMetaResult.exceptionOrNull()))
            }

            webVaultSyncCoordinator?.enqueueUpload(itemId)
            Result.success(baseMetadata)
        } catch (e: Exception) {
            Result.failure(StorageError.ImportFailed("Unexpected error importing asset", e))
        }
    }

    override suspend fun batchImport(
        source: ImportSource,
        sourceUriPaths: List<String>,
        targetCategory: VaultCategoryType
    ): Result<List<BaseVaultItem>> {
        val importedList = mutableListOf<BaseVaultItem>()
        sourceUriPaths.forEach { path ->
            val result = importFromSource(source, path, targetCategory)
            result.getOrNull()?.let { importedList.add(it) }
        }
        return Result.success(importedList)
    }
}
