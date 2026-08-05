package com.example.ui.onboarding

/**
 * Steps in the onboarding flow.
 */
enum class OnboardingStep(val stepNumber: Int, val title: String) {
    WELCOME(1, "Welcome"),
    RECOVERY_EMAIL(2, "Recovery Email"),
    CREATE_PIN(3, "Vault PIN"),
    CONFIRM_PIN(4, "Confirm PIN"),
    RECOVERY_CODES(5, "Recovery Codes"),
    TOTP_SETUP(6, "2FA Authenticator"),
    FINISH(7, "Setup Complete")
}

/**
 * State container for the onboarding flow.
 */
data class OnboardingUiState(
    val currentStep: OnboardingStep = OnboardingStep.WELCOME,
    
    // Step 2: Recovery Email
    val recoveryEmail: String = "",
    val emailError: String? = null,

    // Step 3 & 4: Vault PIN
    val pin: String = "",
    val pinMasked: Boolean = true,
    val confirmPin: String = "",
    val pinError: String? = null,

    // Step 5: Recovery Codes
    val recoveryCodes: List<String> = emptyList(),
    val hasSavedRecoveryCodes: Boolean = false,

    // Step 6: TOTP
    val totpSecret: String = "",
    val totpVerificationCode: String = "",
    val totpError: String? = null,
    val isTotpVerified: Boolean = false,

    // Persistence & Completion
    val isOnboardingCompleted: Boolean = false,
    val snackbarMessage: String? = null
)
