package com.example.data.vault.document

import com.example.data.model.DocumentType
import com.example.data.storage.model.StorageError

/**
 * Document Verification Utility.
 *
 * Responsibilities:
 * - Validates structural header integrity of imported documents before encryption.
 * - Detects truncated, zero-byte, or corrupted files.
 * - Flags corrupted documents to move to Quarantine.
 */
object DocumentVerifier {

    sealed interface VerificationResult {
        object Valid : VerificationResult
        data class Corrupted(val reason: String) : VerificationResult
    }

    fun verify(bytes: ByteArray, documentType: DocumentType): VerificationResult {
        if (bytes.isEmpty()) {
            return VerificationResult.Corrupted("Document byte stream is empty (0 bytes).")
        }

        return when (documentType) {
            DocumentType.PDF -> {
                if (bytes.size < 5) {
                    VerificationResult.Corrupted("PDF file too short.")
                } else if (bytes[0] == 0x25.toByte() && // %
                    bytes[1] == 0x50.toByte() && // P
                    bytes[2] == 0x44.toByte() && // D
                    bytes[3] == 0x46.toByte() && // F
                    bytes[4] == 0x2D.toByte()    // -
                ) {
                    VerificationResult.Valid
                } else {
                    VerificationResult.Corrupted("Invalid PDF header magic bytes.")
                }
            }
            DocumentType.DOCX, DocumentType.XLSX, DocumentType.PPTX,
            DocumentType.ZIP, DocumentType.APK -> {
                if (bytes.size < 4) {
                    VerificationResult.Corrupted("ZIP/Office container too short.")
                } else if (bytes[0] == 0x50.toByte() && // P
                    bytes[1] == 0x4B.toByte() && // K
                    bytes[2] == 0x03.toByte() &&
                    bytes[3] == 0x04.toByte()
                ) {
                    VerificationResult.Valid
                } else {
                    VerificationResult.Corrupted("Invalid ZIP container magic header.")
                }
            }
            DocumentType.TXT, DocumentType.CSV, DocumentType.JSON,
            DocumentType.XML, DocumentType.HTML -> {
                // Text validation: check for valid printable text or UTF encoding without null byte flood
                val sampleSize = minOf(bytes.size, 1024)
                var nullCount = 0
                for (i in 0 until sampleSize) {
                    if (bytes[i] == 0.toByte()) nullCount++
                }
                if (nullCount > sampleSize * 0.3) {
                    VerificationResult.Corrupted("Text document contains anomalous binary null bytes.")
                } else {
                    VerificationResult.Valid
                }
            }
            else -> VerificationResult.Valid
        }
    }
}
