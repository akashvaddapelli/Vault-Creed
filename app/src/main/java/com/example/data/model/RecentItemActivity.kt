package com.example.data.model

import java.util.UUID

enum class RecentAccessType {
    VIEWED,
    EDITED,
    IMPORTED,
    EXPORTED
}

/**
 * Reusable metadata model for tracking recently accessed or modified vault items.
 */
data class RecentItemActivity(
    val id: String = UUID.randomUUID().toString(),
    val itemId: String,
    val itemTitle: String,
    val category: VaultCategoryType,
    val timestamp: Long = System.currentTimeMillis(),
    val accessType: RecentAccessType = RecentAccessType.VIEWED
)
