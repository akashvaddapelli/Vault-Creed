package com.example.data.vault.image.model

import com.example.data.model.BaseVaultItem
import com.example.data.storage.model.StorageError

/**
 * States representing the progress of a single image import operation.
 */
sealed interface ImageImportState {
    object Preparing : ImageImportState
    data class Validating(val sourceUri: String) : ImageImportState
    data class ExtractingMetadata(val sourceUri: String) : ImageImportState
    data class CheckingDuplicate(val checksum: String) : ImageImportState
    object Encrypting : ImageImportState
    object Saving : ImageImportState
    data class Completed(val item: BaseVaultItem) : ImageImportState
    data class Failed(val error: StorageError) : ImageImportState
    object Cancelled : ImageImportState
    data class DuplicateDetected(val existingItem: BaseVaultItem) : ImageImportState
}

/**
 * State representing batch image import progress.
 */
data class BatchImageImportProgress(
    val totalCount: Int = 0,
    val processedCount: Int = 0,
    val currentFileName: String = "",
    val currentState: ImageImportState = ImageImportState.Preparing,
    val importedItems: List<BaseVaultItem> = emptyList(),
    val failedItems: List<Pair<String, StorageError>> = emptyList(),
    val duplicatesCount: Int = 0,
    val isFinished: Boolean = false
)

/**
 * Safe extracted image metadata container.
 * Strictly contains non-personal, safe structural properties.
 */
data class ExtractedImageMetadata(
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val orientationDegrees: Int,
    val dateCreated: Long?,
    val dateModified: Long?
)
