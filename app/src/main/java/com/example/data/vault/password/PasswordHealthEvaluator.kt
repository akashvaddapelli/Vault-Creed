package com.example.data.vault.password

import com.example.data.model.VaultItemPayload
import java.util.concurrent.TimeUnit

data class PasswordHealthReport(
    val totalPasswords: Int = 0,
    val veryStrongCount: Int = 0,
    val strongCount: Int = 0,
    val mediumCount: Int = 0,
    val weakCount: Int = 0,
    val veryWeakCount: Int = 0,
    val reusedPasswordsCount: Int = 0,
    val expiredCount: Int = 0,
    val missingRecoveryEmailCount: Int = 0,
    val missingWebsiteUrlCount: Int = 0,
    val duplicateAccountsCount: Int = 0,
    val recentlyUpdatedCount: Int = 0,
    val healthScore: Int = 100, // 0 to 100
    val securityInsights: List<String> = emptyList()
)

/**
 * Calculates Password Vault Health metrics & generates actionable local Security Insights.
 * Strictly uses metadata & secure calculations. Zero external APIs.
 */
object PasswordHealthEvaluator {

    fun evaluate(items: List<VaultItemPayload.Password>): PasswordHealthReport {
        if (items.isEmpty()) {
            return PasswordHealthReport(healthScore = 100)
        }

        val total = items.size
        var veryStrong = 0
        var strong = 0
        var medium = 0
        var weak = 0
        var veryWeak = 0
        var expired = 0
        var missingRecovery = 0
        var missingWebsite = 0
        var recentlyUpdated = 0

        val now = System.currentTimeMillis()
        val thirtyDaysMs = TimeUnit.DAYS.toMillis(30)

        // 1. Password Fingerprint Grouping for Reused Passwords
        val fingerprintMap = mutableMapOf<String, Int>()
        items.forEach { item ->
            if (item.passwordFingerprint.isNotBlank()) {
                fingerprintMap[item.passwordFingerprint] = (fingerprintMap[item.passwordFingerprint] ?: 0) + 1
            }
        }
        val reusedPasswordsCount = items.count {
            it.passwordFingerprint.isNotBlank() && (fingerprintMap[it.passwordFingerprint] ?: 0) > 1
        }

        // 2. Duplicate Account Grouping (same username/email across multiple items)
        val accountMap = mutableMapOf<String, Int>()
        items.forEach { item ->
            val identity = when {
                item.username.isNotBlank() -> item.username.trim().lowercase()
                item.email.isNotBlank() -> item.email.trim().lowercase()
                else -> ""
            }
            if (identity.isNotBlank()) {
                accountMap[identity] = (accountMap[identity] ?: 0) + 1
            }
        }
        val duplicateAccountsCount = items.count { item ->
            val identity = when {
                item.username.isNotBlank() -> item.username.trim().lowercase()
                item.email.isNotBlank() -> item.email.trim().lowercase()
                else -> ""
            }
            identity.isNotBlank() && (accountMap[identity] ?: 0) > 1
        }

        // 3. Individual Item Metrics
        items.forEach { item ->
            when (item.passwordStrength.lowercase()) {
                "very strong" -> veryStrong++
                "strong" -> strong++
                "medium" -> medium++
                "weak" -> weak++
                "very weak" -> veryWeak++
                else -> medium++
            }

            if (PasswordExpiry.isExpired(item.metadata.modifiedAt, item.expiryIntervalDays)) {
                expired++
            }

            if (item.recoveryEmail.isBlank()) {
                missingRecovery++
            }

            if (item.websiteUrl.isBlank()) {
                missingWebsite++
            }

            if (now - item.metadata.modifiedAt <= thirtyDaysMs) {
                recentlyUpdated++
            }
        }

        // 4. Calculate Overall Health Score (0 - 100)
        var scoreDeductions = 0
        scoreDeductions += (veryWeak * 25)
        scoreDeductions += (weak * 15)
        scoreDeductions += (reusedPasswordsCount * 15)
        scoreDeductions += (expired * 10)
        scoreDeductions += (missingRecovery * 5)

        val healthScore = (100 - (scoreDeductions / total.coerceAtLeast(1))).coerceIn(10, 100)

        // 5. Generate Actionable Security Insights
        val insights = mutableListOf<String>()
        if (veryWeak + weak > 0) {
            insights.add("${veryWeak + weak} password(s) have weak security strength. Upgrade them with complex characters.")
        }
        if (reusedPasswordsCount > 0) {
            insights.add("$reusedPasswordsCount password(s) are reused across multiple accounts. Reusing passwords increases breach risks.")
        }
        if (expired > 0) {
            insights.add("$expired password(s) have exceeded their configured expiry interval.")
        }
        if (duplicateAccountsCount > 0) {
            insights.add("$duplicateAccountsCount duplicate account username/email logins detected.")
        }
        if (missingRecovery > 0) {
            insights.add("$missingRecovery credential(s) do not have a recovery email assigned.")
        }
        if (missingWebsite > 0) {
            insights.add("$missingWebsite credential(s) are missing a website URL.")
        }
        if (insights.isEmpty()) {
            insights.add("Your Password Vault health is excellent. All passwords are unique and strong.")
        }

        return PasswordHealthReport(
            totalPasswords = total,
            veryStrongCount = veryStrong,
            strongCount = strong,
            mediumCount = medium,
            weakCount = weak,
            veryWeakCount = veryWeak,
            reusedPasswordsCount = reusedPasswordsCount,
            expiredCount = expired,
            missingRecoveryEmailCount = missingRecovery,
            missingWebsiteUrlCount = missingWebsite,
            duplicateAccountsCount = duplicateAccountsCount,
            recentlyUpdatedCount = recentlyUpdated,
            healthScore = healthScore,
            securityInsights = insights
        )
    }
}
