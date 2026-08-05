package com.example.data.storage.contract

import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.storage.model.StorageEvent
import kotlinx.coroutines.flow.Flow

/**
 * Domain repository contract unifying metadata, payload persistence, and storage event broadcasting.
 */
interface StorageRepository {
    suspend fun saveItem(payload: VaultItemPayload, rawBytes: ByteArray): Result<BaseVaultItem>
    suspend fun getItemPayload(itemId: String): Result<VaultItemPayload>
    suspend fun getItemRawBytes(itemId: String): Result<ByteArray>
    suspend fun deleteItem(itemId: String): Result<Unit>
    fun observeItemsByCategory(category: VaultCategoryType): Flow<List<BaseVaultItem>>
    fun observeStorageEvents(): Flow<StorageEvent>
}
