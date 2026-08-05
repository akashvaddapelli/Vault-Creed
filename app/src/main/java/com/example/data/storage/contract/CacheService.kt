package com.example.data.storage.contract

/**
 * Interface contract for unified multi-level cache management.
 */
interface CacheService {
    suspend fun clearMemoryCache()
    suspend fun clearTemporaryCache()
    suspend fun clearThumbnailCache()
    suspend fun clearMetadataCache()
    suspend fun purgeAllCaches()
}
