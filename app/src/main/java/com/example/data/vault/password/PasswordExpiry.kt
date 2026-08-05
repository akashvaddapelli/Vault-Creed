package com.example.data.vault.password

import java.util.concurrent.TimeUnit

enum class ExpiryOption(val days: Long, val label: String) {
    NEVER(0L, "Never Expire"),
    DAYS_30(30L, "30 Days"),
    DAYS_60(60L, "60 Days"),
    DAYS_90(90L, "90 Days"),
    DAYS_180(180L, "180 Days"),
    DAYS_365(365L, "365 Days");

    companion object {
        fun fromDays(days: Long): ExpiryOption {
            return values().firstOrNull { it.days == days } ?: NEVER
        }
    }
}

enum class ExpiryStatus(val label: String) {
    FRESH("Fresh"),
    AGING("Aging"),
    EXPIRED("Expired")
}

/**
 * Expiry tracking calculation engine for passwords.
 */
object PasswordExpiry {

    fun calculateStatus(lastModifiedTimestamp: Long, intervalDays: Long): ExpiryStatus {
        if (intervalDays <= 0L) return ExpiryStatus.FRESH

        val now = System.currentTimeMillis()
        val elapsedMs = now - lastModifiedTimestamp
        val totalAllowedMs = TimeUnit.DAYS.toMillis(intervalDays)

        if (elapsedMs >= totalAllowedMs) {
            return ExpiryStatus.EXPIRED
        }

        // Aging if elapsed > 70% of allowed time
        return if (elapsedMs > (totalAllowedMs * 0.70)) {
            ExpiryStatus.AGING
        } else {
            ExpiryStatus.FRESH
        }
    }

    fun isExpired(lastModifiedTimestamp: Long, intervalDays: Long): Boolean {
        return calculateStatus(lastModifiedTimestamp, intervalDays) == ExpiryStatus.EXPIRED
    }
}
