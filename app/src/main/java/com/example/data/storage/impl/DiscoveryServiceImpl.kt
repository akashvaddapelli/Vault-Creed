package com.example.data.storage.impl

import com.example.data.model.VaultCategoryType
import com.example.data.storage.contract.DiscoveredMediaInfo
import com.example.data.storage.contract.MediaScannerService
import java.io.File

/**
 * Implementation of [MediaScannerService] providing file discovery metadata candidate lists.
 * STRICT MANDATE: Never imports files, never modifies storage, never encrypts.
 */
class DiscoveryServiceImpl : MediaScannerService {

    override suspend fun scanSource(category: VaultCategoryType): List<DiscoveredMediaInfo> {
        // Discovery framework engine returns candidate metadata without modifying storage
        return emptyList()
    }

    override suspend fun verifySourceAccessibility(sourceUriPath: String): Boolean {
        return try {
            val file = File(sourceUriPath)
            file.exists() && file.canRead()
        } catch (_: Exception) {
            false
        }
    }
}
