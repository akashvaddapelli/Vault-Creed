package com.example.ui.vault

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import com.example.domain.PinValidator
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultPinScreen(
    viewModel: VaultPinViewModel,
    onSuccessUnlocked: () -> Unit,
    onCancelBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val haptic = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()

    // Shake Animation setup for invalid PIN
    val shakeOffset = remember { Animatable(0f) }

    LaunchedEffect(uiState.triggerShake) {
        if (uiState.triggerShake) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            coroutineScope.launch {
                shakeOffset.animateTo(
                    targetValue = 0f,
                    animationSpec = keyframes {
                        durationMillis = 400
                        0.0f at 0
                        -25f at 50
                        25f at 100
                        -20f at 150
                        20f at 200
                        -10f at 250
                        10f at 300
                        0.0f at 400
                    }
                )
                viewModel.clearShakeTrigger()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { },
                navigationIcon = {
                    IconButton(
                        onClick = onCancelBack,
                        modifier = Modifier.testTag("vault_pin_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.ArrowBack,
                            contentDescription = "Back to Dashboard"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = maxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp)
                    .offset { IntOffset(shakeOffset.value.roundToInt(), 0) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(top = 16.dp)
            ) {
                // Lock Icon Header
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(com.example.ui.theme.GoldSecurity.copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = "Vault Locked",
                        tint = com.example.ui.theme.GoldSecurity,
                        modifier = Modifier.size(32.dp)
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "Unlock Vault",
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.Bold
                    ),
                    color = com.example.ui.theme.MaroonBrand
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "Enter your Vault PIN to access protected content",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                Spacer(modifier = Modifier.height(28.dp))

                // Masked PIN Dot Display
                val enteredLength = uiState.pinInput.length
                val displayDots = enteredLength.coerceIn(PinValidator.MIN_DIGITS, PinValidator.MAX_DIGITS)
                val dotSize = if (displayDots > 8) 14.dp else 18.dp
                val dotSpacing = if (displayDots > 8) 8.dp else 14.dp
                Row(
                    horizontalArrangement = Arrangement.spacedBy(dotSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .testTag("vault_pin_dots_row")
                        .semantics {
                            contentDescription = "$enteredLength PIN digits entered"
                        }
                ) {
                    for (i in 0 until displayDots) {
                        val isFilled = i < enteredLength
                        Box(
                            modifier = Modifier
                                .size(dotSize)
                                .clip(CircleShape)
                                .background(
                                    if (isFilled) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outlineVariant
                                )
                                .testTag(if (isFilled) "vault_pin_dot_filled_$i" else "vault_pin_dot_empty_$i")
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Error Message Notice (Strictly non-revealing error text)
                if (uiState.errorMessage != null) {
                    Text(
                        text = uiState.errorMessage!!,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("vault_pin_error_text")
                    )
                } else {
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }

            // Numeric Tactile Keypad
            Column(
                modifier = Modifier.padding(bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Keypad Rows
                val keypadRows = listOf(
                    listOf("1", "2", "3"),
                    listOf("4", "5", "6"),
                    listOf("7", "8", "9")
                )

                for (row in keypadRows) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        for (digit in row) {
                            KeypadButton(
                                text = digit,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    viewModel.onPinNumberClick(digit)
                                },
                                testTag = "keypad_btn_$digit"
                            )
                        }
                    }
                }

                // Bottom Row: Clear, 0, Backspace / Unlock
                Row(
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Clear Button
                    IconButtonKeypad(
                        icon = Icons.Default.Clear,
                        contentDescription = "Clear PIN",
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            viewModel.onPinClear()
                        },
                        testTag = "keypad_btn_clear"
                    )

                    // Digit 0
                    KeypadButton(
                        text = "0",
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            viewModel.onPinNumberClick("0")
                        },
                        testTag = "keypad_btn_0"
                    )

                    // Backspace Button
                    IconButtonKeypad(
                        icon = Icons.Default.Backspace,
                        contentDescription = "Backspace",
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            viewModel.onPinBackspace()
                        },
                        testTag = "keypad_btn_backspace"
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Unlock Button
                Button(
                    onClick = {
                        viewModel.unlockVault(onSuccess = onSuccessUnlocked)
                    },
                    enabled = uiState.pinInput.isNotEmpty() && !uiState.isUnlocking,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("vault_unlock_button"),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = com.example.ui.theme.LightSaffron,
                        contentColor = com.example.ui.theme.CharcoalText
                    )
                ) {
                    if (uiState.isUnlocking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.LockOpen,
                            contentDescription = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Unlock Vault",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                TextButton(
                    onClick = { viewModel.onForgotPinClicked() },
                    modifier = Modifier.testTag("vault_forgot_pin_button")
                ) {
                    Text(
                        text = "Forgot PIN?",
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
        }
    }

    if (uiState.showForgotPinDialog) {
        when (uiState.forgotPinStep) {
            ForgotPinStep.ENTER_RECOVERY_CODE -> {
                AlertDialog(
                    onDismissRequest = { viewModel.onDismissForgotPinDialog() },
                    title = {
                        Text(
                            text = "Reset Vault PIN",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                        )
                    },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                text = "Enter one of your single-use recovery codes to reset your Vault PIN.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            OutlinedTextField(
                                value = uiState.recoveryCodeInput,
                                onValueChange = { viewModel.onRecoveryCodeInputChanged(it) },
                                label = { Text("Recovery Code") },
                                placeholder = { Text("XXXX-XXXX-XXXX") },
                                singleLine = true,
                                isError = uiState.forgotPinError != null,
                                supportingText = uiState.forgotPinError?.let { err ->
                                    {
                                        Text(
                                            text = err,
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.testTag("forgot_pin_error_text")
                                        )
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("forgot_pin_recovery_code_input")
                            )
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = { viewModel.verifyRecoveryCodeForPinReset() },
                            modifier = Modifier.testTag("forgot_pin_verify_code_button")
                        ) {
                            Text("Verify Code")
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { viewModel.onDismissForgotPinDialog() },
                            modifier = Modifier.testTag("forgot_pin_cancel_button")
                        ) {
                            Text("Cancel")
                        }
                    }
                )
            }
            ForgotPinStep.SET_NEW_PIN -> {
                AlertDialog(
                    onDismissRequest = { viewModel.onDismissForgotPinDialog() },
                    title = {
                        Text(
                            text = "Set New Vault PIN",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                        )
                    },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                text = "Enter a new 6 to 12 digit PIN for your Vault.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            OutlinedTextField(
                                value = uiState.newPinInput,
                                onValueChange = { viewModel.onNewPinInputChanged(it) },
                                label = { Text("New PIN (6-12 digits)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("forgot_pin_new_pin_input")
                            )

                            OutlinedTextField(
                                value = uiState.confirmPinInput,
                                onValueChange = { viewModel.onConfirmPinInputChanged(it) },
                                label = { Text("Confirm New PIN") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                isError = uiState.forgotPinError != null,
                                supportingText = uiState.forgotPinError?.let { err ->
                                    {
                                        Text(
                                            text = err,
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.testTag("forgot_pin_error_text")
                                        )
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("forgot_pin_confirm_pin_input")
                            )
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = { viewModel.submitNewPinFromRecovery(onSuccess = onSuccessUnlocked) },
                            modifier = Modifier.testTag("forgot_pin_submit_new_pin_button")
                        ) {
                            Text("Set PIN & Unlock")
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { viewModel.onDismissForgotPinDialog() },
                            modifier = Modifier.testTag("forgot_pin_cancel_button")
                        ) {
                            Text("Cancel")
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun KeypadButton(
    text: String,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        onClick = onClick,
        modifier = Modifier
            .size(72.dp)
            .testTag(testTag),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        tonalElevation = 1.dp
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 24.sp
                ),
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun IconButtonKeypad(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    testTag: String
) {
    Surface(
        onClick = onClick,
        modifier = Modifier
            .size(72.dp)
            .testTag(testTag),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(26.dp)
            )
        }
    }
}
