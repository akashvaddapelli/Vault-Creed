package com.example.data.storage.contract

import com.example.data.storage.model.StorageHealthMetrics

/**
 * Service contract for internal health monitoring of the vault storage engine.
 * Provides diagnostics, metrics analysis, capacity estimates, and corruption counts.
 */
interface StorageHealthService {
    suspend fun getStorageHealthMetrics(): Result<StorageHealthMetrics>
    suspend fun performHealthCheck(): Result<StorageHealthMetrics>
}
