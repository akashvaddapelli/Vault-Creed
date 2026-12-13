package com.example.data.storage.model

enum class StorageHealthStatus {
    EXCELLENT,
    HEALTHY,
    WARNING,
    DEGRADED,
    CRITICAL
}

data class StorageHealthMetrics(
    val totalEncryptedItems: Int,
    val totalEncryptedStorageSizeBytes: Long,
    val totalMetadataRecords: Int,
    val trashSizeBytes: Long,
    val quarantineSizeBytes: Long,
    val temporaryStorageUsageBytes: Long,
    val cacheUsageBytes: Long,
    val availableDeviceStorageBytes: Long,
    val estimatedRemainingVaultCapacityBytes: Long,
    val integrityFailuresCount: Int,
    val corruptedItemsCount: Int,
    val healthStatus: StorageHealthStatus,
    val checkedAtTimestamp: Long = System.currentTimeMillis(),
    val totalDeviceStorageBytes: Long = 0L,
    val thumbnailTempSizeBytes: Long = 0L,
    val thumbnailsStorageSizeBytes: Long = 0L,
    val categoryStorageBytes: Map<String, Long> = emptyMap()
)
