package com.example.data.storage.model

import com.example.data.model.VaultCategoryType
import java.util.UUID

/**
 * Domain-level storage events emitted by storage components.
 * Fully reusable across UI, audit logging, and reactive state management without coupling to persistent implementation.
 */
sealed class StorageEvent(
    val eventId: String = UUID.randomUUID().toString(),
    val timestamp: Long = System.currentTimeMillis()
) {
    data class Imported(
        val itemId: String,
        val category: VaultCategoryType,
        val sizeBytes: Long
    ) : StorageEvent()

    data class Opened(
        val itemId: String,
        val category: VaultCategoryType
    ) : StorageEvent()

    data class Modified(
        val itemId: String,
        val category: VaultCategoryType
    ) : StorageEvent()

    data class Exported(
        val itemId: String,
        val category: VaultCategoryType,
        val isTemporary: Boolean
    ) : StorageEvent()

    data class Moved(
        val itemId: String,
        val sourceCategory: VaultCategoryType,
        val targetCategory: VaultCategoryType
    ) : StorageEvent()

    data class Trashed(
        val itemId: String,
        val category: VaultCategoryType
    ) : StorageEvent()

    data class Restored(
        val itemId: String,
        val category: VaultCategoryType
    ) : StorageEvent()

    data class PermanentlyDeleted(
        val itemId: String,
        val category: VaultCategoryType
    ) : StorageEvent()

    data class Tagged(
        val itemId: String,
        val tagCount: Int
    ) : StorageEvent()

    data class Favorited(
        val itemId: String,
        val isFavorite: Boolean
    ) : StorageEvent()

    data class Pinned(
        val itemId: String,
        val isPinned: Boolean
    ) : StorageEvent()

    data class Locked(
        val itemId: String,
        val category: VaultCategoryType
    ) : StorageEvent()

    data class Quarantined(
        val itemId: String,
        val reason: String
    ) : StorageEvent()
}
