package com.example.data.vault.image

import android.net.Uri
import com.example.data.vault.image.model.BatchImageImportProgress
import com.example.data.vault.image.model.ImageImportState
import kotlinx.coroutines.flow.Flow

/**
 * Contract interface for the secure image ingestion pipeline into the encrypted Vault.
 */
interface ImageImportService {
    fun importImageUri(uri: Uri, customTitle: String? = null): Flow<ImageImportState>
    fun batchImportImageUris(uris: List<Uri>): Flow<BatchImageImportProgress>
}
