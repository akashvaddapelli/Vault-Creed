package com.example.data.vault.document

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.example.data.vault.document.model.ExtractedDocumentMetadata
import java.io.File

/**
 * Safe Document Metadata Extractor.
 *
 * Responsibilities:
 * - Queries ContentResolver for file display name, size, and dates.
 * - Resolves MIME type and document category without inspecting body content.
 * - For PDF documents: opens a temporary ParcelFileDescriptor to query page count via [PdfRenderer].
 * - Strictly avoids reading or indexing document body text.
 */
class DocumentMetadataExtractor(private val context: Context) {

    fun extractMetadata(uri: Uri): Result<ExtractedDocumentMetadata> {
        return try {
            val contentResolver = context.contentResolver
            var displayName = "Document_${System.currentTimeMillis()}"
            var sizeBytes = 0L
            var dateModified: Long? = null

            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)

                    if (nameIndex != -1) {
                        val name = cursor.getString(nameIndex)
                        if (!name.isNull_or_blank()) {
                            displayName = name
                        }
                    }
                    if (sizeIndex != -1) {
                        sizeBytes = cursor.getLong(sizeIndex)
                    }
                }
            }

            val mimeType = contentResolver.getType(uri) ?: "application/octet-stream"
            val extension = DocumentFormatValidator.sanitizeExtension(displayName)
            val docType = DocumentFormatValidator.resolveDocumentType(extension, mimeType)
            val docCategory = DocumentFormatValidator.resolveCategoryName(docType)

            // Extract page count for PDF documents safely using PdfRenderer
            var pageCount: Int? = null
            if (docType == com.example.data.model.DocumentType.PDF) {
                try {
                    val pfd = contentResolver.openFileDescriptor(uri, "r")
                    pfd?.use { descriptor ->
                        val renderer = PdfRenderer(descriptor)
                        pageCount = renderer.pageCount
                        renderer.close()
                    }
                } catch (_: Exception) {
                    // Non-fatal if page count cannot be extracted
                }
            }

            Result.success(
                ExtractedDocumentMetadata(
                    displayName = displayName,
                    extension = extension,
                    sizeBytes = sizeBytes,
                    dateCreated = System.currentTimeMillis(),
                    dateModified = dateModified ?: System.currentTimeMillis(),
                    mimeType = mimeType,
                    documentType = docType,
                    documentCategory = docCategory,
                    pageCount = pageCount
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun String?.isNull_or_blank(): Boolean = this == null || this.trim().isEmpty()
}
