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

import com.example.ui.search.UniversalSearchScreen
import com.example.ui.search.UniversalSearchViewModel
import com.example.ui.search.SearchFilters
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.health.StorageHealthDashboardScreen
import com.example.ui.health.StorageHealthDashboardViewModel
import com.example.ui.audit.AuditCenterScreen
import com.example.ui.audit.AuditCenterViewModel
import com.example.data.model.BaseVaultItem
import com.example.security.configureAppCheck
import com.example.ui.ai.AiAssistantScreen
import com.example.ui.ai.AiAssistantViewModel

enum class AppScreen {
    ONBOARDING,
    DIAGNOSTIC,
    DASHBOARD,
    VAULT_PIN,
    VAULT_HOME,
    VAULT_CATEGORY,
    SEARCH,
    SETTINGS,
    STORAGE_HEALTH,
    AUDIT_CENTER,
    AI_ASSISTANT
}

class MainActivity : ComponentActivity() {

    private lateinit var securityPreferences: SecurityPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Configure Firebase App Check with launch intent before any UI, ViewModels, or Firebase calls
        configureAppCheck(this, intent)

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

                val searchViewModel: UniversalSearchViewModel = viewModel(
                    factory = UniversalSearchViewModel.Factory(applicationContext)
                )

                val settingsViewModel: SettingsViewModel = viewModel(
                    factory = SettingsViewModel.Factory(applicationContext)
                )

                val healthViewModel: StorageHealthDashboardViewModel = viewModel(
                    factory = StorageHealthDashboardViewModel.Factory(applicationContext)
                )

                val auditViewModel: AuditCenterViewModel = viewModel(
                    factory = AuditCenterViewModel.Factory(applicationContext)
                )

                val aiAssistantViewModel: AiAssistantViewModel = viewModel(
                    factory = AiAssistantViewModel.Factory(applicationContext)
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
                                },
                                onOpenStorageHealth = {
                                    healthViewModel.loadHealthAndStats()
                                    currentScreen = AppScreen.STORAGE_HEALTH
                                },
                                onOpenFavoritesSearch = {
                                    searchViewModel.setFilters(SearchFilters(isFavoriteOnly = true))
                                    currentScreen = AppScreen.SEARCH
                                },
                                onOpenRecentsSearch = {
                                    searchViewModel.setFilters(SearchFilters(isRecentlyViewedOnly = true))
                                    currentScreen = AppScreen.SEARCH
                                },
                                onOpenSettings = {
                                    currentScreen = AppScreen.SETTINGS
                                },
                                onOpenAuditCenter = {
                                    currentScreen = AppScreen.AUDIT_CENTER
                                },
                                onOpenAiAssistant = {
                                    currentScreen = AppScreen.AI_ASSISTANT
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
                        AppScreen.SEARCH -> {
                            UniversalSearchScreen(
                                viewModel = searchViewModel,
                                onBackClicked = {
                                    currentScreen = AppScreen.DASHBOARD
                                },
                                onNavigateToItem = { item ->
                                    selectedVaultCategory = item.category
                                    currentScreen = AppScreen.VAULT_CATEGORY
                                }
                            )
                        }
                        AppScreen.SETTINGS -> {
                            SettingsScreen(
                                viewModel = settingsViewModel,
                                onBackClicked = {
                                    currentScreen = AppScreen.DASHBOARD
                                }
                            )
                        }
                        AppScreen.STORAGE_HEALTH -> {
                            StorageHealthDashboardScreen(
                                viewModel = healthViewModel,
                                onBackClicked = {
                                    currentScreen = AppScreen.DASHBOARD
                                }
                            )
                        }
                        AppScreen.AUDIT_CENTER -> {
                            AuditCenterScreen(
                                viewModel = auditViewModel,
                                onBackClicked = {
                                    currentScreen = AppScreen.DASHBOARD
                                }
                            )
                        }
                        AppScreen.AI_ASSISTANT -> {
                            AiAssistantScreen(
                                viewModel = aiAssistantViewModel,
                                onBackClicked = {
                                    currentScreen = AppScreen.DASHBOARD
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
