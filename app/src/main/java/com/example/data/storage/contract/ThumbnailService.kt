package com.example.data.storage.contract

/**
 * Contract for thumbnail metadata management and cached visual preview references.
 */
interface ThumbnailService {
    suspend fun getThumbnailPath(itemId: String): Result<String?>
    suspend fun hasThumbnail(itemId: String): Boolean
    suspend fun invalidateThumbnail(itemId: String): Result<Unit>
    suspend fun clearThumbnailCache(): Result<Unit>
}
