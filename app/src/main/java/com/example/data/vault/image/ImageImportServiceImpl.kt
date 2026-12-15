package com.example.data.vault.image

import android.content.Context
import android.net.Uri
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.IntegrityService
import com.example.data.storage.contract.MetadataService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultEntityMapper
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.data.storage.model.StorageError
import com.example.data.storage.model.VaultFileLifecycleState
import com.example.data.vault.image.model.BatchImageImportProgress
import com.example.data.vault.image.model.ImageImportState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.UUID

import com.example.data.storage.contract.ThumbnailService

/**
 * Production implementation of [ImageImportService] orchestrating the secure image import pipeline.
 *
 * Execution Steps:
 * 1. Validate MIME type format against [ImageFormatValidator].
 * 2. Extract safe structural metadata (dimensions, orientation, size) via [ImageMetadataExtractor].
 * 3. Calculate unencrypted payload SHA-256 checksum via [IntegrityService].
 * 4. Duplicate Detection: Query existing active items in Room database. If checksum matches, emit [ImageImportState.DuplicateDetected] and halt import.
 * 5. Generate encrypted thumbnail via [ThumbnailService].
 * 6. Encrypt payload via Keystore AES-256 [EncryptionService].
 * 7. Zero-Memory Wipe: Immediately overwrite and clear unencrypted memory byte arrays to maintain Zero-Disk Trace policy.
 * 8. Write encrypted binary payload to vault storage sandbox via [StorageService].
 * 9. Save [VaultItemPayload.Image] metadata index entry into Room database via [MetadataService].
 * 10. Emit audit trail log event via [AuditLogService].
 */
class ImageImportServiceImpl(
    private val context: Context,
    private val encryptionService: EncryptionService,
    private val storageService: StorageService,
    private val metadataService: MetadataService,
    private val integrityService: IntegrityService,
    private val vaultDao: VaultDao,
    private val auditLogService: AuditLogService? = null,
    private val thumbnailService: ThumbnailService? = null,
    private val metadataExtractor: ImageMetadataExtractor = ImageMetadataExtractor(context),
    private val webVaultSyncCoordinator: com.example.data.webvault.WebVaultSyncCoordinator? = null
) : ImageImportService {

    override fun importImageUri(uri: Uri, customTitle: String?): Flow<ImageImportState> = flow {
        emit(ImageImportState.Preparing)
        val uriString = uri.toString()
        emit(ImageImportState.Validating(uriString))

        // Step 1: Extract safe structural metadata
        emit(ImageImportState.ExtractingMetadata(uriString))
        val metaResult = metadataExtractor.extractMetadata(uri)
        if (metaResult.isFailure) {
            val err = StorageError.ImportFailed("Failed to extract metadata for $uriString", metaResult.exceptionOrNull())
            emit(ImageImportState.Failed(err))
            return@flow
        }
        val metadata = metaResult.getOrThrow()

        // Validate MIME type
        if (!ImageFormatValidator.isSupportedMimeType(metadata.mimeType)) {
            val err = StorageError.ImportFailed("Unsupported image format: ${metadata.mimeType}")
            emit(ImageImportState.Failed(err))
            return@flow
        }

        // Step 2: Read InputStream & compute SHA-256 checksum
        val rawBytes: ByteArray
        val checksum: String
        try {
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw StorageError.ImportFailed("Cannot open input stream for $uriString")
            rawBytes = inputStream.use { it.readBytes() }
            checksum = integrityService.calculateChecksum(rawBytes, "SHA-256")
        } catch (e: Exception) {
            val err = StorageError.ImportFailed("Failed reading image stream for $uriString", e)
            emit(ImageImportState.Failed(err))
            return@flow
        }

        // Image Verification Stage: Ensure payload is actually a decodable image
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            rawBytes.fill(0)
            auditLogService?.logEvent(
                eventType = AuditEventType.CORRUPTED_IMAGE_DETECTED,
                description = "Image asset verification failed: malformed or corrupted image file ($uriString)",
                severity = AuditLogSeverity.WARNING
            )
            val err = StorageError.CorruptedData(
                message = "Image asset verification failed: file is not a valid decodable image ($uriString)"
            )
            emit(ImageImportState.Failed(err))
            return@flow
        }

        // Step 3: Duplicate detection
        emit(ImageImportState.CheckingDuplicate(checksum))
        try {
            val existingEntities = vaultDao.getAllItemsSync()
            val duplicate = existingEntities.find { it.checksum == checksum && it.status == VaultItemStatus.ACTIVE.name }
            if (duplicate != null) {
                rawBytes.fill(0) // Zero memory buffer immediately
                val domainDuplicate = VaultEntityMapper.toDomain(duplicate)
                emit(ImageImportState.DuplicateDetected(domainDuplicate))
                return@flow
            }
        } catch (_: Exception) {
            // Non-blocking fallback if query fails
        }

        // Step 4: Encrypt raw payload & generate encrypted thumbnail
        emit(ImageImportState.Encrypting)
        val itemId = UUID.randomUUID().toString()

        // Generate and store encrypted thumbnail payload
        thumbnailService?.let { thumbSvc ->
            try {
                thumbSvc.generateAndStoreThumbnail(itemId, rawBytes)
            } catch (_: Exception) {
                // Non-blocking thumbnail generation fallback
            }
        }

        val encryptResult = encryptionService.encrypt(rawBytes)

        // Zero-Memory Wipe on raw bytes
        rawBytes.fill(0)

        val encryptedBytes = encryptResult.getOrElse {
            val err = StorageError.ImportFailed("Encryption failed for $uriString", it)
            emit(ImageImportState.Failed(err))
            return@flow
        }

        // Step 5: Save encrypted payload
        emit(ImageImportState.Saving)
        val writeResult = storageService.writeEncryptedPayload(itemId, encryptedBytes)
        if (writeResult.isFailure) {
            val err = StorageError.ImportFailed("Storage write failed for $uriString", writeResult.exceptionOrNull())
            emit(ImageImportState.Failed(err))
            return@flow
        }

        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

        // Step 6: Save metadata in Room DB
        val title = customTitle ?: metadata.displayName
        val baseItem = BaseVaultItem(
            id = itemId,
            title = title,
            displayName = metadata.displayName,
            category = VaultCategoryType.IMAGES,
            createdAt = metadata.dateCreated ?: System.currentTimeMillis(),
            modifiedAt = metadata.dateModified ?: System.currentTimeMillis(),
            sizeBytes = metadata.sizeBytes,
            checksum = checksum,
            checksumAlgorithm = "SHA-256",
            securityProfileVersion = encryptionService.getSecurityProfileVersion(),
            status = VaultItemStatus.ACTIVE
        )

        val imagePayload = VaultItemPayload.Image(
            metadata = baseItem,
            width = metadata.width,
            height = metadata.height,
            orientationDegrees = metadata.orientationDegrees,
            mimeType = metadata.mimeType,
            isHdr = metadata.isHdr,
            colorSpace = metadata.colorSpace
        )

        val saveMetaResult = (metadataService as MetadataServiceImpl).saveMetadataWithPayload(imagePayload)
        if (saveMetaResult.isFailure) {
            storageService.deletePayload(itemId)
            val err = StorageError.ImportFailed("Metadata save failed for $uriString", saveMetaResult.exceptionOrNull())
            emit(ImageImportState.Failed(err))
            return@flow
        }

        // Step 7: Audit log record
        auditLogService?.logEvent(
            eventType = AuditEventType.ITEM_IMPORTED,
            description = "Successfully imported image asset: ${metadata.displayName} (ID: $itemId)",
            severity = AuditLogSeverity.INFO,
            actorId = "SYSTEM",
            metadataJson = "{\"itemId\":\"$itemId\",\"mimeType\":\"${metadata.mimeType}\",\"sizeBytes\":${metadata.sizeBytes}}"
        )

        webVaultSyncCoordinator?.enqueueUpload(itemId)

        emit(ImageImportState.Completed(baseItem))
    }

    override fun batchImportImageUris(uris: List<Uri>): Flow<BatchImageImportProgress> = flow {
        val total = uris.size
        val imported = mutableListOf<BaseVaultItem>()
        val failed = mutableListOf<Pair<String, StorageError>>()
        var duplicates = 0

        uris.forEachIndexed { index, uri ->
            importImageUri(uri).collect { state ->
                val currentProgress = BatchImageImportProgress(
                    totalCount = total,
                    processedCount = index,
                    currentFileName = uri.lastPathSegment ?: uri.toString(),
                    currentState = state,
                    importedItems = imported.toList(),
                    failedItems = failed.toList(),
                    duplicatesCount = duplicates,
                    isFinished = false
                )
                emit(currentProgress)

                when (state) {
                    is ImageImportState.Completed -> imported.add(state.item)
                    is ImageImportState.Failed -> failed.add(Pair(uri.toString(), state.error))
                    is ImageImportState.DuplicateDetected -> duplicates++
                    else -> {}
                }
            }
        }

        emit(
            BatchImageImportProgress(
                totalCount = total,
                processedCount = total,
                currentFileName = "",
                currentState = ImageImportState.Preparing,
                importedItems = imported,
                failedItems = failed,
                duplicatesCount = duplicates,
                isFinished = true
            )
        )
    }
}
