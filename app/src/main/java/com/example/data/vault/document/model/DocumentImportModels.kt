package com.example.data.vault.document.model

import com.example.data.model.BaseVaultItem
import com.example.data.model.DocumentType
import com.example.data.storage.model.StorageError

/**
 * Extracted Safe Document Metadata schema.
 * Contains non-sensitive file header information.
 */
data class ExtractedDocumentMetadata(
    val displayName: String,
    val extension: String,
    val sizeBytes: Long,
    val dateCreated: Long? = null,
    val dateModified: Long? = null,
    val mimeType: String,
    val documentType: DocumentType,
    val documentCategory: String,
    val pageCount: Int? = null
)

/**
 * State flow emitted during document ingestion pipeline.
 */
sealed interface DocumentImportState {
    object Preparing : DocumentImportState
    data class Validating(val uriString: String) : DocumentImportState
    data class ExtractingMetadata(val uriString: String) : DocumentImportState
    data class VerifyingDocument(val uriString: String) : DocumentImportState
    data class CheckingDuplicate(val checksum: String) : DocumentImportState
    object Encrypting : DocumentImportState
    object Saving : DocumentImportState
    data class Completed(val item: BaseVaultItem) : DocumentImportState
    data class DuplicateDetected(val existingItem: BaseVaultItem) : DocumentImportState
    data class Failed(val error: StorageError) : DocumentImportState
}

/**
 * Batch document import progress state.
 */
data class BatchDocumentImportProgress(
    val totalCount: Int,
    val processedCount: Int,
    val currentFileName: String,
    val currentState: DocumentImportState,
    val importedItems: List<BaseVaultItem> = emptyList(),
    val failedItems: List<Pair<String, StorageError>> = emptyList(),
    val duplicatesCount: Int = 0,
    val isFinished: Boolean = false
)
