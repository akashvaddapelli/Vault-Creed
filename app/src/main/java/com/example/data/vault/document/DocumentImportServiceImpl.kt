package com.example.data.vault.document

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
import com.example.data.vault.document.model.BatchDocumentImportProgress
import com.example.data.vault.document.model.DocumentImportState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.UUID

/**
 * Production implementation of [DocumentImportService] orchestrating the secure document import pipeline.
 *
 * Pipeline Steps:
 * 1. Select Document: Process Storage Access Framework (SAF) document Uri.
 * 2. Extract Safe Metadata: Extract non-sensitive metadata (display name, extension, size, dates, mimeType, category) via [DocumentMetadataExtractor].
 * 3. Verify Document: Validate header magic bytes and structural integrity via [DocumentVerifier].
 *    - If corrupted: Log [AuditEventType.DOCUMENT_CORRUPTED] and [AuditEventType.DOCUMENT_QUARANTINED], emit [DocumentImportState.Failed].
 * 4. Compute Checksum: Read raw bytes and calculate SHA-256 integrity digest via [IntegrityService].
 * 5. Duplicate Detection: Query existing active items in Room database. If checksum matches, emit [DocumentImportState.DuplicateDetected] and halt import.
 * 6. Encrypt Payload: Encrypt raw byte array with hardware-backed Keystore AES-256 [EncryptionService].
 * 7. Zero-Memory Wipe: Overwrite and zero unencrypted memory byte array immediately.
 * 8. Store Encrypted File: Write encrypted payload to sandbox storage via [StorageService].
 * 9. Room Metadata: Save [VaultItemPayload.Document] index record in Room DB via [MetadataService].
 * 10. Audit Log: Log [AuditEventType.DOCUMENT_IMPORTED] event via [AuditLogService].
 */
class DocumentImportServiceImpl(
    private val context: Context,
    private val encryptionService: EncryptionService,
    private val storageService: StorageService,
    private val metadataService: MetadataService,
    private val integrityService: IntegrityService,
    private val vaultDao: VaultDao,
    private val auditLogService: AuditLogService? = null,
    private val metadataExtractor: DocumentMetadataExtractor = DocumentMetadataExtractor(context),
    private val thumbnailService: com.example.data.storage.contract.ThumbnailService = com.example.data.storage.impl.ThumbnailServiceImpl(context, encryptionService),
    private val webVaultSyncCoordinator: com.example.data.webvault.WebVaultSyncCoordinator? = null
) : DocumentImportService {

    override fun importDocumentUri(uri: Uri, customTitle: String?): Flow<DocumentImportState> = flow {
        emit(DocumentImportState.Preparing)
        val uriString = uri.toString()
        emit(DocumentImportState.Validating(uriString))

        // Step 1: Extract safe structural metadata
        emit(DocumentImportState.ExtractingMetadata(uriString))
        val metaResult = metadataExtractor.extractMetadata(uri)
        if (metaResult.isFailure) {
            val err = StorageError.ImportFailed("Failed to extract metadata for $uriString", metaResult.exceptionOrNull())
            emit(DocumentImportState.Failed(err))
            return@flow
        }
        val metadata = metaResult.getOrThrow()

        // Step 2: Read raw bytes & calculate SHA-256 checksum
        val rawBytes: ByteArray
        val checksum: String
        try {
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw StorageError.ImportFailed("Cannot open input stream for $uriString")
            rawBytes = inputStream.use { it.readBytes() }
            checksum = integrityService.calculateChecksum(rawBytes, "SHA-256")
        } catch (e: Exception) {
            val err = StorageError.ImportFailed("Failed reading document stream for $uriString", e)
            emit(DocumentImportState.Failed(err))
            return@flow
        }

        // Step 3: Verify document structural validity
        emit(DocumentImportState.VerifyingDocument(uriString))
        val verification = DocumentVerifier.verify(rawBytes, metadata.documentType)
        if (verification is DocumentVerifier.VerificationResult.Corrupted) {
            rawBytes.fill(0) // Zero memory buffer immediately
            
            auditLogService?.logEvent(
                eventType = AuditEventType.DOCUMENT_CORRUPTED,
                description = "Corrupted document detected during import: ${metadata.displayName} (${verification.reason})",
                severity = AuditLogSeverity.WARNING
            )
            auditLogService?.logEvent(
                eventType = AuditEventType.DOCUMENT_QUARANTINED,
                description = "Quarantined malformed document file: ${metadata.displayName}",
                severity = AuditLogSeverity.WARNING
            )

            val err = StorageError.CorruptedData(
                message = "Document verification failed: ${verification.reason}"
            )
            emit(DocumentImportState.Failed(err))
            return@flow
        }

        // Step 4: Duplicate detection
        emit(DocumentImportState.CheckingDuplicate(checksum))
        try {
            val existingEntities = vaultDao.getAllItemsSync()
            val duplicate = existingEntities.find { it.checksum == checksum && it.status == VaultItemStatus.ACTIVE.name }
            if (duplicate != null) {
                rawBytes.fill(0) // Zero memory buffer immediately
                val domainDuplicate = VaultEntityMapper.toDomain(duplicate)
                emit(DocumentImportState.DuplicateDetected(domainDuplicate))
                return@flow
            }
        } catch (_: Exception) {
            // Non-blocking fallback if duplicate query fails
        }

        // Step 5: Encrypt raw payload & generate PDF preview thumbnail
        emit(DocumentImportState.Encrypting)
        val itemId = UUID.randomUUID().toString()

        var hasPdfThumbnail = false
        if (metadata.documentType == com.example.data.model.DocumentType.PDF) {
            val thumbRes = thumbnailService.generatePdfThumbnail(itemId, rawBytes)
            if (thumbRes.isSuccess) {
                hasPdfThumbnail = true
                auditLogService?.logEvent(
                    eventType = AuditEventType.PDF_PREVIEW_GENERATED,
                    description = "Generated encrypted PDF preview thumbnail for $itemId",
                    severity = AuditLogSeverity.INFO
                )
            }
        }

        val encryptResult = encryptionService.encrypt(rawBytes)

        // Zero-Memory Wipe on unencrypted bytes
        rawBytes.fill(0)

        val encryptedBytes = encryptResult.getOrElse {
            val err = StorageError.ImportFailed("Encryption failed for $uriString", it)
            emit(DocumentImportState.Failed(err))
            return@flow
        }

        // Step 6: Store encrypted payload
        emit(DocumentImportState.Saving)
        val writeResult = storageService.writeEncryptedPayload(itemId, encryptedBytes)
        if (writeResult.isFailure) {
            val err = StorageError.ImportFailed("Storage write failed for $uriString", writeResult.exceptionOrNull())
            emit(DocumentImportState.Failed(err))
            return@flow
        }

        storageService.updateLifecycleState(itemId, VaultFileLifecycleState.AVAILABLE)

        // Step 7: Save Room DB metadata index
        val title = customTitle ?: metadata.displayName
        val baseItem = BaseVaultItem(
            id = itemId,
            title = title,
            displayName = metadata.displayName,
            category = VaultCategoryType.DOCUMENTS,
            createdAt = metadata.dateCreated ?: System.currentTimeMillis(),
            modifiedAt = metadata.dateModified ?: System.currentTimeMillis(),
            sizeBytes = metadata.sizeBytes,
            checksum = checksum,
            checksumAlgorithm = "SHA-256",
            securityProfileVersion = encryptionService.getSecurityProfileVersion(),
            status = VaultItemStatus.ACTIVE,
            hasThumbnail = hasPdfThumbnail
        )

        val docPayload = VaultItemPayload.Document(
            metadata = baseItem,
            documentType = metadata.documentType,
            pageCount = metadata.pageCount,
            mimeType = metadata.mimeType,
            extension = metadata.extension,
            documentCategory = metadata.documentCategory
        )

        val saveMetaResult = (metadataService as MetadataServiceImpl).saveMetadataWithPayload(docPayload)
        if (saveMetaResult.isFailure) {
            storageService.deletePayload(itemId)
            val err = StorageError.ImportFailed("Metadata save failed for $uriString", saveMetaResult.exceptionOrNull())
            emit(DocumentImportState.Failed(err))
            return@flow
        }

        // Step 8: Log Audit Event
        auditLogService?.logEvent(
            eventType = AuditEventType.DOCUMENT_IMPORTED,
            description = "Successfully imported document: ${metadata.displayName} (Type: ${metadata.documentType}, ID: $itemId)",
            severity = AuditLogSeverity.INFO,
            actorId = "SYSTEM",
            metadataJson = "{\"itemId\":\"$itemId\",\"documentType\":\"${metadata.documentType}\",\"extension\":\"${metadata.extension}\",\"sizeBytes\":${metadata.sizeBytes}}"
        )

        webVaultSyncCoordinator?.enqueueUpload(itemId)

        emit(DocumentImportState.Completed(baseItem))
    }

    override fun batchImportDocumentUris(uris: List<Uri>): Flow<BatchDocumentImportProgress> = flow {
        val total = uris.size
        val imported = mutableListOf<BaseVaultItem>()
        val failed = mutableListOf<Pair<String, StorageError>>()
        var duplicates = 0

        uris.forEachIndexed { index, uri ->
            importDocumentUri(uri).collect { state ->
                val currentProgress = BatchDocumentImportProgress(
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
                    is DocumentImportState.Completed -> imported.add(state.item)
                    is DocumentImportState.Failed -> failed.add(Pair(uri.toString(), state.error))
                    is DocumentImportState.DuplicateDetected -> duplicates++
                    else -> {}
                }
            }
        }

        emit(
            BatchDocumentImportProgress(
                totalCount = total,
                processedCount = total,
                currentFileName = "",
                currentState = DocumentImportState.Preparing,
                importedItems = imported,
                failedItems = failed,
                duplicatesCount = duplicates,
                isFinished = true
            )
        )
    }
}
