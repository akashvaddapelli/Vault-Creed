package com.example.ui.onboarding

import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.onboarding.steps.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    viewModel: OnboardingViewModel,
    onProceedToApp: (() -> Unit)? = null
) {
    val uiState by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.snackbarMessage) {
        uiState.snackbarMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    if (uiState.isOnboardingCompleted) {
        SetupCompletedScreen(
            recoveryEmail = uiState.recoveryEmail,
            onResetOnboarding = { viewModel.resetOnboarding() },
            onProceedToApp = onProceedToApp
        )
        return
    }

    Scaffold(
        topBar = {
            Column {
                CenterAlignedTopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Shield,
                                contentDescription = null,
                                tint = com.example.ui.theme.GoldSecurity,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Vault Creed",
                                style = MaterialTheme.typography.titleLarge.copy(
                                    fontWeight = FontWeight.Bold
                                ),
                                color = com.example.ui.theme.MaroonBrand
                            )
                        }
                    },
                    navigationIcon = {
                        if (uiState.currentStep != OnboardingStep.WELCOME && uiState.currentStep != OnboardingStep.FINISH) {
                            IconButton(
                                onClick = { viewModel.navigateBack() },
                                modifier = Modifier.testTag("onboarding_back_button")
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Back"
                                )
                            }
                        }
                    },
                    actions = {
                        if (uiState.currentStep != OnboardingStep.WELCOME && uiState.currentStep != OnboardingStep.FINISH) {
                            Text(
                                text = "Step ${uiState.currentStep.stepNumber - 1} of 5",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(end = 16.dp)
                            )
                        }
                    }
                )

                if (uiState.currentStep != OnboardingStep.WELCOME && uiState.currentStep != OnboardingStep.FINISH) {
                    val progress = (uiState.currentStep.stepNumber - 1) / 5f
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        contentWindowInsets = WindowInsets.safeDrawing
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            AnimatedContent(
                targetState = uiState.currentStep,
                transitionSpec = {
                    if (targetState.ordinal > initialState.ordinal) {
                        (slideInHorizontally { width -> width } + fadeIn()).togetherWith(
                            slideOutHorizontally { width -> -width } + fadeOut())
                    } else {
                        (slideInHorizontally { width -> -width } + fadeIn()).togetherWith(
                            slideOutHorizontally { width -> width } + fadeOut())
                    }
                },
                label = "OnboardingStepTransition"
            ) { step ->
                when (step) {
                    OnboardingStep.WELCOME -> {
                        StepWelcome(
                            onGetStarted = { viewModel.onGetStarted() }
                        )
                    }

                    OnboardingStep.RECOVERY_EMAIL -> {
                        StepRecoveryEmail(
                            email = uiState.recoveryEmail,
                            errorMessage = uiState.emailError,
                            onEmailChanged = { viewModel.onEmailChanged(it) },
                            onSubmit = { viewModel.submitEmail() }
                        )
                    }

                    OnboardingStep.CREATE_PIN -> {
                        StepCreatePin(
                            pin = uiState.pin,
                            pinMasked = uiState.pinMasked,
                            errorMessage = uiState.pinError,
                            onPinChanged = { viewModel.onPinChanged(it) },
                            onToggleMask = { viewModel.togglePinMask() },
                            onSubmit = { viewModel.submitPin() }
                        )
                    }

                    OnboardingStep.CONFIRM_PIN -> {
                        StepConfirmPin(
                            confirmPin = uiState.confirmPin,
                            pinMasked = uiState.pinMasked,
                            errorMessage = uiState.pinError,
                            onConfirmPinChanged = { viewModel.onConfirmPinChanged(it) },
                            onToggleMask = { viewModel.togglePinMask() },
                            onSubmit = { viewModel.submitConfirmPin() }
                        )
                    }

                    OnboardingStep.RECOVERY_CODES -> {
                        StepRecoveryCodes(
                            recoveryCodes = uiState.recoveryCodes,
                            hasSavedRecoveryCodes = uiState.hasSavedRecoveryCodes,
                            onToggleSaved = { viewModel.toggleHasSavedRecoveryCodes(it) },
                            onSubmit = { viewModel.submitRecoveryCodes() }
                        )
                    }

                    OnboardingStep.TOTP_SETUP -> {
                        StepTotpSetup(
                            accountEmail = uiState.recoveryEmail,
                            totpSecret = uiState.totpSecret,
                            verificationCode = uiState.totpVerificationCode,
                            errorMessage = uiState.totpError,
                            isVerified = uiState.isTotpVerified,
                            onCodeChanged = { viewModel.onTotpCodeChanged(it) },
                            onVerify = {
                                if (uiState.isTotpVerified) {
                                    viewModel.verifyTotp()
                                } else {
                                    viewModel.verifyTotp()
                                }
                            }
                        )
                    }

                    OnboardingStep.FINISH -> {
                        StepFinish(
                            onFinish = { viewModel.completeOnboarding() }
                        )
                    }
                }
            }
        }
    }
}
