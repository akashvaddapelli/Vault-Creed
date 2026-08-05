package com.example.data.storage.contract

import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.storage.model.ImportSource

/**
 * Contract for importing external assets into the secure vault sandbox.
 */
interface ImportService {
    suspend fun importFromSource(
        source: ImportSource,
        sourceUriPath: String,
        targetCategory: VaultCategoryType,
        customTitle: String? = null
    ): Result<BaseVaultItem>

    suspend fun batchImport(
        source: ImportSource,
        sourceUriPaths: List<String>,
        targetCategory: VaultCategoryType
    ): Result<List<BaseVaultItem>>
}
