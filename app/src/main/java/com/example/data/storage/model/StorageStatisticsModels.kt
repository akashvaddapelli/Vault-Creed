package com.example.data.storage.model

import com.example.data.model.VaultCategoryType

data class CategoryStatistics(
    val categoryName: String,
    val itemCount: Int,
    val totalSizeBytes: Long,
    val averageSizeBytes: Long,
    val lastModifiedTimestamp: Long?,
    val encryptionProfileVersionDistribution: Map<Int, Int>
)

data class VaultStorageStatistics(
    val totalItemCount: Int,
    val totalSizeBytes: Long,
    val averageItemSizeBytes: Long,
    val lastModifiedTimestamp: Long?,
    val categoryBreakdown: Map<String, CategoryStatistics>,
    val globalEncryptionProfileVersionDistribution: Map<Int, Int>,
    val generatedAtTimestamp: Long = System.currentTimeMillis()
)
