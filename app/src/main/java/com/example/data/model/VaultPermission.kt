package com.example.data.model

/**
 * Access control and permission levels for vault items.
 * Prepares the application for multi-user authorization, sharing policies, and hidden vault features.
 */
enum class VaultPermission {
    OWNER,
    READ_ONLY,
    EDITABLE,
    SHARED,
    HIDDEN
}
