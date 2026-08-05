package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.SecurityPreferences
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.launch.DiagnosticScreen
import com.example.ui.launch.DiagnosticViewModel
import com.example.ui.onboarding.OnboardingScreen
import com.example.ui.onboarding.OnboardingViewModel
import com.example.ui.theme.AndroidHelperTheme
import com.example.ui.vault.CategoryDetailScreen
import com.example.data.model.VaultCategoryType
import com.example.ui.vault.VaultHomeScreen
import com.example.ui.vault.VaultPinScreen
import com.example.ui.vault.VaultPinViewModel

enum class AppScreen {
    ONBOARDING,
    DIAGNOSTIC,
    DASHBOARD,
    VAULT_PIN,
    VAULT_HOME,
    VAULT_CATEGORY
}

class MainActivity : ComponentActivity() {

    private lateinit var securityPreferences: SecurityPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        securityPreferences = SecurityPreferences(applicationContext)

        // Lockout Check: If the app is opened within 30 seconds of an invalid TOTP attempt,
        // immediately terminate the activity without displaying any UI or notice.
        if (securityPreferences.isLockedOut()) {
            finish()
            return
        }

        enableEdgeToEdge()

        setContent {
            AndroidHelperTheme {
                val initialScreen = if (securityPreferences.isOnboardingCompleted) {
                    AppScreen.DIAGNOSTIC
                } else {
                    AppScreen.ONBOARDING
                }

                var currentScreen by remember { mutableStateOf(initialScreen) }
                var selectedVaultCategory by remember { mutableStateOf(VaultCategoryType.IMAGES) }

                val onboardingViewModel: OnboardingViewModel = viewModel(
                    factory = OnboardingViewModel.Factory(applicationContext)
                )

                val diagnosticViewModel: DiagnosticViewModel = viewModel(
                    factory = DiagnosticViewModel.Factory(applicationContext)
                )

                val vaultPinViewModel: VaultPinViewModel = viewModel(
                    factory = VaultPinViewModel.Factory(applicationContext)
                )

                AnimatedContent(
                    targetState = currentScreen,
                    transitionSpec = {
                        fadeIn(animationSpec = tween(400)) togetherWith fadeOut(animationSpec = tween(400))
                    },
                    label = "app_navigation_transition"
                ) { screen ->
                    when (screen) {
                        AppScreen.ONBOARDING -> {
                            OnboardingScreen(
                                viewModel = onboardingViewModel,
                                onProceedToApp = {
                                    diagnosticViewModel.checkLockoutStatus()
                                    currentScreen = AppScreen.DIAGNOSTIC
                                }
                            )
                        }
                        AppScreen.DIAGNOSTIC -> {
                            DiagnosticScreen(
                                viewModel = diagnosticViewModel,
                                onSuccessAuthenticated = {
                                    currentScreen = AppScreen.DASHBOARD
                                }
                            )
                        }
                        AppScreen.DASHBOARD -> {
                            DashboardScreen(
                                onLockClicked = {
                                    diagnosticViewModel.checkLockoutStatus()
                                    currentScreen = AppScreen.DIAGNOSTIC
                                },
                                onOpenVault = {
                                    vaultPinViewModel.resetPinState()
                                    currentScreen = AppScreen.VAULT_PIN
                                }
                            )
                        }
                        AppScreen.VAULT_PIN -> {
                            VaultPinScreen(
                                viewModel = vaultPinViewModel,
                                onSuccessUnlocked = {
                                    currentScreen = AppScreen.VAULT_HOME
                                },
                                onCancelBack = {
                                    vaultPinViewModel.resetPinState()
                                    currentScreen = AppScreen.DASHBOARD
                                }
                            )
                        }
                        AppScreen.VAULT_HOME -> {
                            VaultHomeScreen(
                                onCategorySelected = { category ->
                                    selectedVaultCategory = category
                                    currentScreen = AppScreen.VAULT_CATEGORY
                                },
                                onLockVault = {
                                    vaultPinViewModel.resetPinState()
                                    currentScreen = AppScreen.DASHBOARD
                                }
                            )
                        }
                        AppScreen.VAULT_CATEGORY -> {
                            CategoryDetailScreen(
                                categoryType = selectedVaultCategory,
                                onBackClicked = {
                                    currentScreen = AppScreen.VAULT_HOME
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
