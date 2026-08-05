package com.example.data.storage.model

data class StorageConfiguration(
    val trashRetentionPeriodDays: Int = 30,
    val temporaryCacheLifetimeMs: Long = 3600000L, // 1 hour
    val sessionCleanupTimeoutMs: Long = 300000L, // 5 minutes
    val quarantineRetentionPeriodDays: Int = 90,
    val maxCacheSizeBytes: Long = 524288000L, // 500 MB
    val maxThumbnailCacheSizeBytes: Long = 104857600L, // 100 MB
    val storageVersion: Int = 1,
    val securityProfileVersion: Int = 1,
    val futureMigrationFlags: Map<String, Boolean> = mapOf(
        "enableBackgroundIntegrityScan" to true,
        "enableAutoPurgeTrash" to true,
        "enableStrictKeyRotationCheck" to true
    )
)
