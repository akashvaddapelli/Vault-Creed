package com.example.ui.launch

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import com.example.data.SecurityPreferences
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.security.SessionManager
import com.example.security.TotpManager
import com.example.ui.onboarding.steps.StepTotpSetup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResetAuthenticatorScreen(
    securityPreferences: SecurityPreferences,
    sessionManager: SessionManager,
    auditLogService: AuditLogService? = null,
    onResetComplete: () -> Unit,
    onCancel: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val newSecretKey = remember { TotpManager.generateSecretKey() }
    var verificationCode by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var isVerified by remember { mutableStateOf(false) }

    BackHandler {
        onCancel()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Reset Authenticator", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("reset_authenticator_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Cancel and Back"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            color = MaterialTheme.colorScheme.background
        ) {
            StepTotpSetup(
                accountEmail = securityPreferences.recoveryEmail,
                totpSecret = newSecretKey,
                verificationCode = verificationCode,
                errorMessage = errorMessage,
                isVerified = isVerified,
                onCodeChanged = {
                    verificationCode = it.filter { ch -> ch.isDigit() }.take(6)
                    errorMessage = null
                },
                onVerify = {
                    if (isVerified) {
                        onResetComplete()
                        return@StepTotpSetup
                    }

                    if (verificationCode.length != 6) {
                        errorMessage = "Enter a valid 6-digit verification code."
                        return@StepTotpSetup
                    }

                    val isValid = TotpManager.verifyCode(
                        secretKey = newSecretKey,
                        userInputCode = verificationCode
                    )

                    if (isValid) {
                        securityPreferences.totpSecret = newSecretKey
                        securityPreferences.isTotpVerified = true
                        sessionManager.startApplicationSession()
                        isVerified = true
                        errorMessage = null

                        coroutineScope.launch(Dispatchers.IO) {
                            runCatching {
                                auditLogService?.logEvent(
                                    eventType = AuditEventType.TOTP_SUCCESS,
                                    description = "Authenticator secret reset and verified via recovery code.",
                                    severity = AuditLogSeverity.WARNING
                                )
                            }
                        }

                        onResetComplete()
                    } else {
                        errorMessage = "Invalid verification code. Please check your authenticator app."
                    }
                }
            )
        }
    }
}
