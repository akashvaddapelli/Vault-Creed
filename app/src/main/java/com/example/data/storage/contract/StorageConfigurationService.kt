package com.example.data.storage.contract

import com.example.data.storage.model.StorageConfiguration
import kotlinx.coroutines.flow.StateFlow

/**
 * Service contract for managing centralized storage configuration settings.
 */
interface StorageConfigurationService {
    val configuration: StateFlow<StorageConfiguration>
    suspend fun updateConfiguration(transform: (StorageConfiguration) -> StorageConfiguration): Result<Unit>
    suspend fun resetToDefaults(): Result<Unit>
}
