package com.example.data.storage.contract

import com.example.data.storage.model.ExportDestination

/**
 * Contract for securely exporting or sharing items from the vault.
 */
interface ExportService {
    suspend fun exportItem(
        itemId: String,
        destination: ExportDestination
    ): Result<String> // Returns exported file URI/Path or temporary reference

    suspend fun clearExportedCache(): Result<Unit>
}
