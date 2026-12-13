package com.example.security

import com.example.AppScreen

/**
 * Centralized navigation guard enforcing layered authentication boundaries:
 * - Level 0 (ONBOARDING, DIAGNOSTIC): entry / authentication screens
 * - Level 1 (DASHBOARD, VAULT_PIN, SETTINGS, STORAGE_HEALTH, AUDIT_CENTER, AI_ASSISTANT):
 *   requires active application session (TOTP)
 * - Level 2 (VAULT_HOME, VAULT_CATEGORY, SEARCH):
 *   requires active application session AND active, unexpired vault session (Vault PIN)
 */
object ProtectedNavigationGuard {

    fun isProtectedVaultDestination(screen: AppScreen): Boolean {
        return screen == AppScreen.VAULT_HOME ||
            screen == AppScreen.VAULT_CATEGORY ||
            screen == AppScreen.SEARCH
    }

    fun resolveScreen(
        requestedScreen: AppScreen,
        sessionManager: SessionManager,
        sessionTimeoutSeconds: Int? = null
    ): AppScreen {
        return try {
            when (requestedScreen) {
                AppScreen.ONBOARDING,
                AppScreen.DIAGNOSTIC,
                AppScreen.RESET_AUTHENTICATOR -> requestedScreen

                AppScreen.DASHBOARD,
                AppScreen.VAULT_PIN,
                AppScreen.SETTINGS,
                AppScreen.STORAGE_HEALTH,
                AppScreen.AUDIT_CENTER,
                AppScreen.AI_ASSISTANT -> {
                    if (sessionManager.hasValidApplicationSession()) {
                        requestedScreen
                    } else {
                        AppScreen.DIAGNOSTIC
                    }
                }

                AppScreen.VAULT_HOME,
                AppScreen.VAULT_CATEGORY,
                AppScreen.SEARCH -> {
                    when {
                        !sessionManager.hasValidApplicationSession() -> AppScreen.DIAGNOSTIC
                        !sessionManager.hasValidVaultSession(sessionTimeoutSeconds) -> AppScreen.VAULT_PIN
                        else -> requestedScreen
                    }
                }
            }
        } catch (_: Exception) {
            runCatching { sessionManager.lockApplicationSessionNow() }
            AppScreen.DIAGNOSTIC
        }
    }
}
