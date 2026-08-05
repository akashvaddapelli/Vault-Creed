package com.example.data.storage.impl

import com.example.data.storage.contract.CacheService
import com.example.data.storage.contract.SessionStorageService
import com.example.data.storage.contract.ThumbnailService

/**
 * Implementation of [CacheService] coordinating multi-level cache clearing and memory buffer release.
 */
class CacheServiceImpl(
    private val sessionStorageService: SessionStorageService,
    private val thumbnailService: ThumbnailService
) : CacheService {

    override suspend fun clearMemoryCache() {
        sessionStorageService.purgeAllEphemeralData()
    }

    override suspend fun clearTemporaryCache() {
        sessionStorageService.purgeAllEphemeralData()
    }

    override suspend fun clearThumbnailCache() {
        thumbnailService.clearThumbnailCache()
    }

    override suspend fun clearMetadataCache() {
        // Metadata in Room DB is persistent index, in-memory DAO queries naturally invalidate
    }

    override suspend fun purgeAllCaches() {
        clearMemoryCache()
        clearTemporaryCache()
        clearThumbnailCache()
        clearMetadataCache()
    }
}
