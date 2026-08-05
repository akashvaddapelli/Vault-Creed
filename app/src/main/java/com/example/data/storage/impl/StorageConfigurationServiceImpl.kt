package com.example.data.storage.impl

import com.example.data.storage.contract.StorageConfigurationService
import com.example.data.storage.model.StorageConfiguration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Implementation of [StorageConfigurationService] holding thread-safe in-memory configuration state.
 */
class StorageConfigurationServiceImpl(
    initialConfig: StorageConfiguration = StorageConfiguration()
) : StorageConfigurationService {

    private val _configuration = MutableStateFlow(initialConfig)
    override val configuration: StateFlow<StorageConfiguration> = _configuration.asStateFlow()

    override suspend fun updateConfiguration(transform: (StorageConfiguration) -> StorageConfiguration): Result<Unit> {
        return try {
            val current = _configuration.value
            val updated = transform(current)
            _configuration.value = updated
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun resetToDefaults(): Result<Unit> {
        _configuration.value = StorageConfiguration()
        return Result.success(Unit)
    }
}
