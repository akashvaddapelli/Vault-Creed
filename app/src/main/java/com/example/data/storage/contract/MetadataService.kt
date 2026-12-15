package com.example.data.storage.contract

import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import kotlinx.coroutines.flow.Flow

/**
 * Interface contract for managing Level 2 protected item metadata schema, tag associations, and metadata-only search indexing.
 */
interface MetadataService {
    suspend fun getMetadata(itemId: String): Result<BaseVaultItem?>
    suspend fun getAllMetadata(): Result<List<BaseVaultItem>>
    suspend fun saveMetadata(metadata: BaseVaultItem): Result<Unit>
    suspend fun updateMetadata(itemId: String, transform: (BaseVaultItem) -> BaseVaultItem): Result<Unit>
    suspend fun deleteMetadata(itemId: String): Result<Unit>
    fun observeMetadataByCategory(category: VaultCategoryType): Flow<List<BaseVaultItem>>
    suspend fun searchMetadata(query: String): List<BaseVaultItem>
}
