package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.SecurityPreferences
import com.example.security.EnforceSecureWindowFlag
import com.example.security.ProtectedNavigationGuard
import com.example.security.SessionManager
import com.example.security.runVaultIdleTimeoutLoop
import com.example.data.model.VaultItemStatus
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.StorageHealthServiceImpl
import com.example.ui.dashboard.DashboardOverviewSummary
import com.example.ui.dashboard.DashboardScreen
import com.example.ui.health.formatBytes
import com.example.ui.launch.DiagnosticScreen
import com.example.ui.launch.DiagnosticViewModel
import com.example.ui.launch.ResetAuthenticatorScreen
import com.example.ui.onboarding.OnboardingScreen
import com.example.ui.onboarding.OnboardingViewModel
import com.example.ui.theme.AndroidHelperTheme
import com.example.ui.vault.CategoryDetailScreen
import com.example.data.model.VaultCategoryType
import com.example.ui.vault.VaultHomeScreen
import com.example.ui.vault.VaultPinScreen
import com.example.ui.vault.VaultPinViewModel

import com.example.ui.search.SearchNavigationDecision
import com.example.ui.search.UniversalSearchScreen
import com.example.ui.search.UniversalSearchViewModel
import com.example.ui.search.SearchFilters
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.health.StorageHealthDashboardScreen
import com.example.ui.health.StorageHealthDashboardViewModel
import com.example.ui.audit.AuditCenterScreen
import com.example.ui.audit.AuditCenterViewModel
import com.example.security.configureAppCheck
import com.example.ui.ai.AiAssistantScreen
import com.example.ui.ai.AiAssistantViewModel
import com.example.data.storage.impl.ThumbnailServiceImpl
import com.example.ui.settings.RestoreRecoveryManager
import com.example.ui.vault.document.DocumentPreviewTempManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material.ripple.RippleAlpha
import com.example.ui.theme.OrangeWarning
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AppScreen {
    ONBOARDING,
    DIAGNOSTIC,
    RESET_AUTHENTICATOR,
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

private sealed interface PendingVaultDestination {
    data object VaultHome : PendingVaultDestination
    data class VaultCategory(val category: VaultCategoryType) : PendingVaultDestination
    data class Search(val filters: SearchFilters = SearchFilters()) : PendingVaultDestination
    data object Settings : PendingVaultDestination
}

class MainActivity : ComponentActivity() {

    private lateinit var securityPreferences: SecurityPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Configure Firebase App Check with launch intent before any UI, ViewModels, or Firebase calls
        configureAppCheck(this, intent)

        securityPreferences = SecurityPreferences(applicationContext)
        val sessionManager = SessionManager.getInstance(applicationContext)

        // B5/B23 Process-restart cleanup: purge any orphaned decrypted document preview temp files
        // and thumbnail generation temp files left behind by a prior crash or process kill before opening vault UI.
        DocumentPreviewTempManager.purgeAllPreviewTempFiles(applicationContext)
        ThumbnailServiceImpl.purgeThumbnailTempFiles(applicationContext)

        // Lockout Check: If the app is opened within 30 seconds of an invalid TOTP attempt,
        // immediately terminate the activity without displaying any UI or notice.
        if (securityPreferences.isLockedOut()) {
            sessionManager.lockApplicationSessionNow()
            finish()
            return
        }

        // B16 Startup Crash Recovery: Reconcile any interrupted restore BEFORE Room or live vault
        // consumers can open. On unrecoverable/ambiguous evidence, fail closed and preserve evidence.
        val startupRecoveryResult = RestoreRecoveryManager.reconcileOnStartup(applicationContext)

        enableEdgeToEdge()

        if (startupRecoveryResult.isFailure) {
            sessionManager.lockApplicationSessionNow()
            sessionManager.lockVaultSessionNow()
            setContent {
                AndroidHelperTheme {
                    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = stringResource(R.string.recovery_blocked_title),
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(48.dp)
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = stringResource(R.string.recovery_blocked_title),
                                style = MaterialTheme.typography.titleLarge,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.recovery_blocked_message),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(24.dp))
                            Button(
                                onClick = { finish() },
                                modifier = Modifier.testTag("recovery_blocked_close_button")
                            ) {
                                Text(text = stringResource(R.string.recovery_blocked_close_app))
                            }
                        }
                    }
                }
            }
            return
        }

        setContent {
            MainActivityContent(
                applicationContext = applicationContext,
                securityPreferences = securityPreferences,
                sessionManager = sessionManager,
                onRecreateActivity = { recreate() },
                onClearViewModelStore = { viewModelStore.clear() }
            )
        }
    }
}

@Composable
internal fun MainActivityContent(
    applicationContext: android.content.Context,
    securityPreferences: SecurityPreferences,
    sessionManager: SessionManager,
    onRecreateActivity: () -> Unit = {},
    onClearViewModelStore: () -> Unit = {},
    diagnosticViewModelOverride: DiagnosticViewModel? = null,
    vaultPinViewModelOverride: VaultPinViewModel? = null,
    searchViewModelOverride: UniversalSearchViewModel? = null
) {
    val settingsViewModel: SettingsViewModel = viewModel(
        key = "settings_theme",
        factory = SettingsViewModel.Factory(applicationContext)
    )
    val appTheme by settingsViewModel.appTheme.collectAsStateWithLifecycle()
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    val darkTheme = SettingsViewModel.computeDarkTheme(appTheme, systemDark)
    AndroidHelperTheme(darkTheme = darkTheme) {
        val initialScreen = if (securityPreferences.isOnboardingCompleted) {
            AppScreen.DIAGNOSTIC
        } else {
            AppScreen.ONBOARDING
        }

        var currentScreen by remember { mutableStateOf(initialScreen) }
                var selectedVaultCategory by remember { mutableStateOf(VaultCategoryType.IMAGES) }
                var pendingVaultDestination by remember {
                    mutableStateOf<PendingVaultDestination>(PendingVaultDestination.VaultHome)
                }
                var openedCategoryFromDashboardSearch by remember { mutableStateOf(false) }
                var startNewNoteInNotesVault by remember { mutableStateOf(false) }
                var lastDashboardSearchFilters by remember { mutableStateOf(SearchFilters()) }
                var dashboardSummary by remember { mutableStateOf(DashboardOverviewSummary()) }

                val coroutineScope = rememberCoroutineScope()
                val isAppSessionActive by sessionManager.isApplicationSessionActive.collectAsStateWithLifecycle()
                val isVaultSessionActive by sessionManager.isVaultSessionActive.collectAsStateWithLifecycle()

                var dbRebindEpoch by remember { mutableIntStateOf(0) }

                val onboardingViewModel: OnboardingViewModel = viewModel(
                    key = "onboarding_$dbRebindEpoch",
                    factory = OnboardingViewModel.Factory(applicationContext)
                )

                val diagnosticViewModel: DiagnosticViewModel = diagnosticViewModelOverride ?: viewModel(
                    key = "diagnostic_$dbRebindEpoch",
                    factory = DiagnosticViewModel.Factory(applicationContext)
                )

                val vaultPinViewModel: VaultPinViewModel = vaultPinViewModelOverride ?: viewModel(
                    key = "vault_pin_$dbRebindEpoch",
                    factory = VaultPinViewModel.Factory(applicationContext)
                )

                val searchViewModel: UniversalSearchViewModel = searchViewModelOverride ?: viewModel(
                    key = "search_$dbRebindEpoch",
                    factory = UniversalSearchViewModel.Factory(applicationContext)
                )

                val healthViewModel: StorageHealthDashboardViewModel = viewModel(
                    key = "health_$dbRebindEpoch",
                    factory = StorageHealthDashboardViewModel.Factory(applicationContext)
                )

                val auditViewModel: AuditCenterViewModel = viewModel(
                    key = "audit_$dbRebindEpoch",
                    factory = AuditCenterViewModel.Factory(applicationContext)
                )

                val aiAssistantViewModel: AiAssistantViewModel = viewModel(
                    key = "ai_assistant_$dbRebindEpoch",
                    factory = AiAssistantViewModel.Factory(applicationContext)
                )

                val lifecycleOwner = LocalLifecycleOwner.current
                var lifecycleValidationTick by remember { mutableIntStateOf(0) }

                DisposableEffect(lifecycleOwner, sessionManager, searchViewModel) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_STOP -> {
                                DocumentPreviewTempManager.purgeAllPreviewTempFiles(applicationContext)
                                sessionManager.recordAppBackgrounded()
                                searchViewModel.onAppBackgrounded()
                                lifecycleValidationTick++
                            }
                            Lifecycle.Event.ON_START,
                            Lifecycle.Event.ON_RESUME -> {
                                sessionManager.validateSessionOnForeground(
                                    autoLockTimeoutSeconds = securityPreferences.autoLockTimeoutSeconds,
                                    sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                                )
                                searchViewModel.checkSessionValidity()
                                lifecycleValidationTick++
                            }
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                // Force dynamic route resolution across recomposition, session flow updates, and lifecycle checks.
                @Suppress("UNUSED_EXPRESSION")
                isAppSessionActive
                @Suppress("UNUSED_EXPRESSION")
                isVaultSessionActive
                @Suppress("UNUSED_EXPRESSION")
                lifecycleValidationTick

                val effectiveScreen = ProtectedNavigationGuard.resolveScreen(
                    requestedScreen = currentScreen,
                    sessionManager = sessionManager,
                    sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                )

                if (ProtectedNavigationGuard.isProtectedVaultDestination(effectiveScreen)) {
                    EnforceSecureWindowFlag("MainActivityProtectedRoute")
                }

                // Enforce foreground idle timeout on VAULT_HOME / VAULT_CATEGORY without duplicating
                // UniversalSearchViewModel's own one-shot timer when SEARCH is active.
                LaunchedEffect(effectiveScreen, isVaultSessionActive, lifecycleValidationTick) {
                    if (
                        isVaultSessionActive &&
                        (effectiveScreen == AppScreen.VAULT_HOME || effectiveScreen == AppScreen.VAULT_CATEGORY)
                    ) {
                        runVaultIdleTimeoutLoop(
                            sessionManager = sessionManager,
                            sessionTimeoutSecondsProvider = { securityPreferences.sessionTimeoutSeconds },
                            onTimedOut = {
                                DocumentPreviewTempManager.purgeAllPreviewTempFiles(applicationContext)
                                runCatching { sessionManager.lockVaultSessionNow() }
                                lifecycleValidationTick++
                            }
                        )
                    }
                }

                LaunchedEffect(effectiveScreen, dbRebindEpoch, lifecycleValidationTick, isAppSessionActive) {
                    if (effectiveScreen == AppScreen.DASHBOARD && isAppSessionActive) {
                        val loaded = withContext(Dispatchers.IO) {
                            runCatching {
                                val dao = VaultDatabase.liveVaultDao(applicationContext)
                                val healthService = StorageHealthServiceImpl(applicationContext, dao)
                                val metrics = healthService.getStorageHealthMetrics().getOrNull()
                                val allItems = dao.getAllItemsSync()
                                val hasEmailRows = allItems.any { it.category == VaultCategoryType.EMAILS.name }
                                val active = allItems.filter {
                                    it.status == VaultItemStatus.ACTIVE.name &&
                                        !com.example.data.storage.db.VaultLegacyClassifier.isHiddenFromPrimaryVaultViews(it, hasEmailRows)
                                }
                                val favCount = active.count { it.isFavorite }
                                val recentCount = active.size.coerceAtMost(10)
                                val totalItems = metrics?.totalEncryptedItems ?: active.size
                                val storageText = if (metrics != null) {
                                    "${formatBytes(metrics.totalEncryptedStorageSizeBytes)} used • ${formatBytes(metrics.availableDeviceStorageBytes)} free"
                                } else {
                                    "Storage unavailable"
                                }
                                DashboardOverviewSummary(
                                    storageSubtitle = storageText,
                                    favoritesCount = favCount,
                                    recentCount = recentCount,
                                    totalVaultItems = totalItems
                                )
                            }.getOrNull()
                        }
                        if (loaded != null) {
                            dashboardSummary = loaded
                        }
                    }
                }

                LaunchedEffect(isAppSessionActive) {
                    if (isAppSessionActive && (currentScreen == AppScreen.DIAGNOSTIC || currentScreen == AppScreen.ONBOARDING)) {
                        currentScreen = AppScreen.DASHBOARD
                    }
                }

                LaunchedEffect(currentScreen, effectiveScreen, lifecycleValidationTick) {
                    if (effectiveScreen != currentScreen) {
                        if (effectiveScreen == AppScreen.VAULT_PIN) {
                            pendingVaultDestination = when (currentScreen) {
                                AppScreen.SEARCH -> PendingVaultDestination.Search(lastDashboardSearchFilters)
                                AppScreen.VAULT_CATEGORY -> PendingVaultDestination.VaultCategory(selectedVaultCategory)
                                else -> PendingVaultDestination.VaultHome
                            }
                            vaultPinViewModel.resetPinState()
                        } else if (effectiveScreen == AppScreen.DIAGNOSTIC) {
                            pendingVaultDestination = PendingVaultDestination.VaultHome
                            openedCategoryFromDashboardSearch = false
                            startNewNoteInNotesVault = false
                            lastDashboardSearchFilters = SearchFilters()
                            diagnosticViewModel.checkLockoutStatus()
                        }
                        if (effectiveScreen == AppScreen.DIAGNOSTIC || effectiveScreen == AppScreen.VAULT_PIN) {
                            searchViewModel.clearSearchSessionState()
                        }
                        currentScreen = effectiveScreen
                    }
                }

                fun lockVaultToDashboard() {
                    DocumentPreviewTempManager.purgeAllPreviewTempFiles(applicationContext)
                    searchViewModel.clearSearchSessionState()
                    sessionManager.lockVaultSessionNow()
                    coroutineScope.launch { sessionManager.invalidateVaultSession() }
                    vaultPinViewModel.resetPinState()
                    pendingVaultDestination = PendingVaultDestination.VaultHome
                    openedCategoryFromDashboardSearch = false
                    startNewNoteInNotesVault = false
                    lastDashboardSearchFilters = SearchFilters()
                    currentScreen = AppScreen.DASHBOARD
                }

                fun lockAppToDiagnostic() {
                    DocumentPreviewTempManager.purgeAllPreviewTempFiles(applicationContext)
                    searchViewModel.clearSearchSessionState()
                    sessionManager.lockApplicationSessionNow()
                    coroutineScope.launch { sessionManager.invalidateApplicationSession() }
                    vaultPinViewModel.resetPinState()
                    pendingVaultDestination = PendingVaultDestination.VaultHome
                    openedCategoryFromDashboardSearch = false
                    startNewNoteInNotesVault = false
                    lastDashboardSearchFilters = SearchFilters()
                    diagnosticViewModel.checkLockoutStatus()
                    currentScreen = AppScreen.DIAGNOSTIC
                }

                fun navigateBackFromVaultCategory() {
                    if (openedCategoryFromDashboardSearch) {
                        openedCategoryFromDashboardSearch = false
                        searchViewModel.setFilters(lastDashboardSearchFilters)
                        currentScreen = ProtectedNavigationGuard.resolveScreen(
                            requestedScreen = AppScreen.SEARCH,
                            sessionManager = sessionManager,
                            sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                        )
                    } else {
                        currentScreen = ProtectedNavigationGuard.resolveScreen(
                            requestedScreen = AppScreen.VAULT_HOME,
                            sessionManager = sessionManager,
                            sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                        )
                    }
                }

                val handleBackNavigation = effectiveScreen == AppScreen.VAULT_CATEGORY ||
                    effectiveScreen == AppScreen.VAULT_HOME ||
                    effectiveScreen == AppScreen.SEARCH ||
                    effectiveScreen == AppScreen.VAULT_PIN ||
                    effectiveScreen == AppScreen.SETTINGS ||
                    effectiveScreen == AppScreen.STORAGE_HEALTH ||
                    effectiveScreen == AppScreen.AUDIT_CENTER ||
                    effectiveScreen == AppScreen.RESET_AUTHENTICATOR

                BackHandler(enabled = handleBackNavigation) {
                    when (effectiveScreen) {
                        AppScreen.VAULT_CATEGORY -> navigateBackFromVaultCategory()
                        AppScreen.VAULT_HOME,
                        AppScreen.SEARCH -> lockVaultToDashboard()
                        AppScreen.RESET_AUTHENTICATOR -> lockAppToDiagnostic()
                        AppScreen.VAULT_PIN -> {
                            vaultPinViewModel.resetPinState()
                            pendingVaultDestination = PendingVaultDestination.VaultHome
                            openedCategoryFromDashboardSearch = false
                            lastDashboardSearchFilters = SearchFilters()
                            currentScreen = ProtectedNavigationGuard.resolveScreen(
                                requestedScreen = AppScreen.DASHBOARD,
                                sessionManager = sessionManager,
                                sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                            )
                        }
                        AppScreen.SETTINGS,
                        AppScreen.STORAGE_HEALTH,
                        AppScreen.AUDIT_CENTER -> {
                            currentScreen = ProtectedNavigationGuard.resolveScreen(
                                requestedScreen = AppScreen.DASHBOARD,
                                sessionManager = sessionManager,
                                sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                            )
                        }
                        AppScreen.ONBOARDING,
                        AppScreen.DIAGNOSTIC,
                        AppScreen.DASHBOARD,
                        AppScreen.AI_ASSISTANT -> Unit
                    }
                }

                AnimatedContent(
                    targetState = effectiveScreen,
                    transitionSpec = {
                        fadeIn(animationSpec = tween(400)) togetherWith fadeOut(animationSpec = tween(400))
                    },
                    label = "app_navigation_transition"
                ) { screen ->
                    val isPreVaultAuthScreen = screen == AppScreen.ONBOARDING ||
                        screen == AppScreen.DIAGNOSTIC ||
                        screen == AppScreen.RESET_AUTHENTICATOR ||
                        screen == AppScreen.VAULT_PIN
                    @OptIn(ExperimentalMaterial3Api::class)
                    val subtleVaultRipple = remember {
                        RippleConfiguration(
                            color = OrangeWarning,
                            rippleAlpha = RippleAlpha(
                                draggedAlpha = 0.04f,
                                focusedAlpha = 0.04f,
                                hoveredAlpha = 0.03f,
                                pressedAlpha = 0.05f
                            )
                        )
                    }
                    @OptIn(ExperimentalMaterial3Api::class)
                    CompositionLocalProvider(
                        LocalRippleConfiguration provides if (isPreVaultAuthScreen) {
                            LocalRippleConfiguration.current
                        } else {
                            subtleVaultRipple
                        }
                    ) {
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
                                    if (!sessionManager.hasValidApplicationSession()) {
                                        sessionManager.startApplicationSession()
                                    }
                                    currentScreen = AppScreen.DASHBOARD
                                },
                                onRecoveryCodeAccepted = {
                                    currentScreen = AppScreen.RESET_AUTHENTICATOR
                                }
                            )
                        }
                        AppScreen.RESET_AUTHENTICATOR -> {
                            val resetAuditService = remember(dbRebindEpoch) {
                                com.example.data.storage.impl.AuditLogServiceImpl(
                                    com.example.data.storage.db.VaultDatabase.liveAuditLogDao(applicationContext),
                                    applicationContext
                                )
                            }
                            ResetAuthenticatorScreen(
                                securityPreferences = securityPreferences,
                                sessionManager = sessionManager,
                                auditLogService = resetAuditService,
                                onResetComplete = {
                                    currentScreen = AppScreen.DASHBOARD
                                },
                                onCancel = {
                                    lockAppToDiagnostic()
                                }
                            )
                        }
                        AppScreen.DASHBOARD -> {
                            DashboardScreen(
                                onLockClicked = {
                                    lockAppToDiagnostic()
                                },
                                onOpenVault = {
                                    openedCategoryFromDashboardSearch = false
                                    lastDashboardSearchFilters = SearchFilters()
                                    pendingVaultDestination = PendingVaultDestination.VaultHome
                                    vaultPinViewModel.resetPinState()
                                    currentScreen = AppScreen.VAULT_PIN
                                },
                                onOpenStorageHealth = {
                                    healthViewModel.loadHealthAndStats()
                                    currentScreen = AppScreen.STORAGE_HEALTH
                                },
                                onOpenFavoritesSearch = {
                                    val favFilters = SearchFilters(isFavoriteOnly = true)
                                    openedCategoryFromDashboardSearch = false
                                    lastDashboardSearchFilters = favFilters
                                    pendingVaultDestination = PendingVaultDestination.Search(favFilters)
                                    vaultPinViewModel.resetPinState()
                                    currentScreen = AppScreen.VAULT_PIN
                                },
                                onOpenRecentsSearch = {
                                    val recentFilters = SearchFilters(isRecentlyViewedOnly = true)
                                    openedCategoryFromDashboardSearch = false
                                    lastDashboardSearchFilters = recentFilters
                                    pendingVaultDestination = PendingVaultDestination.Search(recentFilters)
                                    vaultPinViewModel.resetPinState()
                                    currentScreen = AppScreen.VAULT_PIN
                                },
                                onOpenSettings = {
                                    if (!SettingsViewModel.isSensitiveActionAllowed(
                                            requirePin = settingsViewModel.requirePinForSensitive.value,
                                            isPinVerified = false
                                        )
                                    ) {
                                        pendingVaultDestination = PendingVaultDestination.Settings
                                        vaultPinViewModel.resetPinState()
                                        currentScreen = AppScreen.VAULT_PIN
                                    } else {
                                        currentScreen = AppScreen.SETTINGS
                                    }
                                },
                                onOpenAuditCenter = {
                                    currentScreen = AppScreen.AUDIT_CENTER
                                },
                                onOpenAiAssistant = {
                                    currentScreen = AppScreen.AI_ASSISTANT
                                },
                                overviewSummary = dashboardSummary
                            )
                        }
                        AppScreen.VAULT_PIN -> {
                            VaultPinScreen(
                                viewModel = vaultPinViewModel,
                                onSuccessUnlocked = {
                                    if (!sessionManager.hasValidVaultSession(securityPreferences.sessionTimeoutSeconds)) {
                                        sessionManager.startVaultSession()
                                    }
                                    coroutineScope.launch(Dispatchers.IO) {
                                        com.example.data.storage.db.VaultSensitiveDataMigrator.migrateOnUnlock(applicationContext)
                                    }
                                    val destination = pendingVaultDestination
                                    pendingVaultDestination = PendingVaultDestination.VaultHome
                                    val targetScreen = when (destination) {
                                        PendingVaultDestination.VaultHome -> AppScreen.VAULT_HOME
                                        is PendingVaultDestination.VaultCategory -> {
                                            selectedVaultCategory = destination.category
                                            AppScreen.VAULT_CATEGORY
                                        }
                                        is PendingVaultDestination.Search -> {
                                            searchViewModel.setFilters(destination.filters)
                                            AppScreen.SEARCH
                                        }
                                        PendingVaultDestination.Settings -> AppScreen.SETTINGS
                                    }
                                    currentScreen = ProtectedNavigationGuard.resolveScreen(
                                        requestedScreen = targetScreen,
                                        sessionManager = sessionManager,
                                        sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                                    )
                                },
                                onCancelBack = {
                                    vaultPinViewModel.resetPinState()
                                    pendingVaultDestination = PendingVaultDestination.VaultHome
                                    currentScreen = AppScreen.DASHBOARD
                                }
                            )
                        }
                        AppScreen.VAULT_HOME -> {
                            VaultHomeScreen(
                                onCategorySelected = { category ->
                                    openedCategoryFromDashboardSearch = false
                                    startNewNoteInNotesVault = false
                                    if (sessionManager.hasValidVaultSession(securityPreferences.sessionTimeoutSeconds)) {
                                        selectedVaultCategory = category
                                        currentScreen = AppScreen.VAULT_CATEGORY
                                    } else {
                                        pendingVaultDestination = PendingVaultDestination.VaultCategory(category)
                                        vaultPinViewModel.resetPinState()
                                        currentScreen = ProtectedNavigationGuard.resolveScreen(
                                            requestedScreen = AppScreen.VAULT_CATEGORY,
                                            sessionManager = sessionManager,
                                            sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                                        )
                                    }
                                },
                                onLockVault = {
                                    lockVaultToDashboard()
                                },
                                sessionManager = sessionManager,
                                securityPreferences = securityPreferences,
                                onNewNoteSelected = {
                                    openedCategoryFromDashboardSearch = false
                                    startNewNoteInNotesVault = true
                                    if (sessionManager.hasValidVaultSession(securityPreferences.sessionTimeoutSeconds)) {
                                        selectedVaultCategory = VaultCategoryType.NOTES
                                        currentScreen = AppScreen.VAULT_CATEGORY
                                    } else {
                                        pendingVaultDestination = PendingVaultDestination.VaultCategory(VaultCategoryType.NOTES)
                                        vaultPinViewModel.resetPinState()
                                        currentScreen = ProtectedNavigationGuard.resolveScreen(
                                            requestedScreen = AppScreen.VAULT_CATEGORY,
                                            sessionManager = sessionManager,
                                            sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                                        )
                                    }
                                }
                            )
                        }
                        AppScreen.VAULT_CATEGORY -> {
                            CategoryDetailScreen(
                                categoryType = selectedVaultCategory,
                                onBackClicked = {
                                    startNewNoteInNotesVault = false
                                    navigateBackFromVaultCategory()
                                },
                                onAuthRequired = {
                                    startNewNoteInNotesVault = false
                                    pendingVaultDestination = PendingVaultDestination.VaultCategory(selectedVaultCategory)
                                    vaultPinViewModel.resetPinState()
                                    currentScreen = ProtectedNavigationGuard.resolveScreen(
                                        requestedScreen = AppScreen.VAULT_CATEGORY,
                                        sessionManager = sessionManager,
                                        sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                                    )
                                },
                                sessionManagerOverride = sessionManager,
                                securityPreferencesOverride = securityPreferences,
                                onNavigateToCategory = { target ->
                                    startNewNoteInNotesVault = false
                                    selectedVaultCategory = target
                                },
                                startNewNote = startNewNoteInNotesVault,
                                onConsumedStartNewNote = {
                                    startNewNoteInNotesVault = false
                                }
                            )
                        }
                        AppScreen.SEARCH -> {
                            UniversalSearchScreen(
                                viewModel = searchViewModel,
                                onBackClicked = {
                                    lockVaultToDashboard()
                                },
                                onNavigateToItem = { item ->
                                    when (val decision = searchViewModel.authorizeResultNavigation(item)) {
                                        is SearchNavigationDecision.Authorized -> {
                                            openedCategoryFromDashboardSearch = true
                                            selectedVaultCategory = decision.item.category
                                            currentScreen = ProtectedNavigationGuard.resolveScreen(
                                                requestedScreen = AppScreen.VAULT_CATEGORY,
                                                sessionManager = sessionManager,
                                                sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                                            )
                                        }
                                        SearchNavigationDecision.RequiresVaultPin -> {
                                            pendingVaultDestination = PendingVaultDestination.VaultCategory(item.category)
                                            vaultPinViewModel.resetPinState()
                                            currentScreen = AppScreen.VAULT_PIN
                                        }
                                        SearchNavigationDecision.RequiresAppAuth -> {
                                            lockAppToDiagnostic()
                                        }
                                    }
                                },
                                onRequireVaultUnlock = {
                                    pendingVaultDestination = PendingVaultDestination.Search(lastDashboardSearchFilters)
                                    searchViewModel.clearSearchSessionState()
                                    vaultPinViewModel.resetPinState()
                                    currentScreen = ProtectedNavigationGuard.resolveScreen(
                                        requestedScreen = AppScreen.SEARCH,
                                        sessionManager = sessionManager,
                                        sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                                    )
                                },
                                onRequireAppAuth = {
                                    lockAppToDiagnostic()
                                }
                            )
                        }
                        AppScreen.SETTINGS -> {
                            SettingsScreen(
                                viewModel = settingsViewModel,
                                onBackClicked = {
                                    currentScreen = AppScreen.DASHBOARD
                                },
                                onRestoreCompleted = {
                                    lockAppToDiagnostic()
                                    onClearViewModelStore()
                                    dbRebindEpoch++
                                    onRecreateActivity()
                                },
                                onRestoreDatabaseRebound = {
                                    onClearViewModelStore()
                                    dbRebindEpoch++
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
