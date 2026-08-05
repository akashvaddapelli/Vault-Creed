package com.example.data.storage.contract

import com.example.data.model.BaseVaultItem
import com.example.data.storage.model.TrashRetentionPolicy
import kotlinx.coroutines.flow.Flow

/**
 * Contract for soft-deletion (Trash/Recycle Bin), restoration, and retention policy management.
 */
interface TrashService {
    suspend fun moveToTrash(itemId: String): Result<Unit>
    suspend fun restoreFromTrash(itemId: String): Result<Unit>
    suspend fun permanentlyDelete(itemId: String): Result<Unit>
    suspend fun emptyTrash(): Result<Int> // Returns count of purged items
    fun observeTrashedItems(): Flow<List<BaseVaultItem>>
    suspend fun applyRetentionPolicy(policy: TrashRetentionPolicy): Result<Int>
}
