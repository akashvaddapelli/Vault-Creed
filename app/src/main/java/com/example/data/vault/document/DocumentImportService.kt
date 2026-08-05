package com.example.data.vault.document

import android.net.Uri
import com.example.data.vault.document.model.BatchDocumentImportProgress
import com.example.data.vault.document.model.DocumentImportState
import kotlinx.coroutines.flow.Flow

/**
 * Contract interface for the secure document ingestion pipeline into the encrypted Vault.
 */
interface DocumentImportService {
    fun importDocumentUri(uri: Uri, customTitle: String? = null): Flow<DocumentImportState>
    fun batchImportDocumentUris(uris: List<Uri>): Flow<BatchDocumentImportProgress>
}
