package com.example.data.storage.contract

import android.graphics.Bitmap

/**
 * Contract for thumbnail metadata management, encrypted thumbnail storage, and cached visual preview references.
 */
interface ThumbnailService {
    suspend fun generateAndStoreThumbnail(itemId: String, rawImageBytes: ByteArray): Result<Unit>
    suspend fun generatePdfThumbnail(itemId: String, pdfBytes: ByteArray): Result<Unit>
    suspend fun generateVideoThumbnail(itemId: String, sourceUriOrPath: String): Result<Unit>
    suspend fun generateVideoThumbnailFromBytes(itemId: String, videoBytes: ByteArray): Result<Unit>
    suspend fun getDecryptedThumbnailBitmap(itemId: String): Result<Bitmap?>
    suspend fun getThumbnailPath(itemId: String): Result<String?>
    suspend fun hasThumbnail(itemId: String): Boolean
    suspend fun invalidateThumbnail(itemId: String): Result<Unit>
    suspend fun clearThumbnailCache(): Result<Unit>
}
