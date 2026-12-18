package com.example.ui.vault

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.foundation.shape.RoundedCornerShape
import com.example.data.SecurityPreferences
import com.example.domain.PinValidator
import com.example.ui.theme.pressPop3D

@Composable
fun VerifyVaultPinDialog(
    title: String = "Verify Vault PIN",
    subtitle: String = "Enter your Vault PIN to continue.",
    onDismiss: () -> Unit,
    onPinVerified: () -> Unit
) {
    val context = LocalContext.current
    val securityPreferences = remember(context) { SecurityPreferences(context.applicationContext) }
    var enteredPin by remember { mutableStateOf("") }
    var pinError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(title, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = enteredPin,
                    onValueChange = {
                        enteredPin = it.filter { ch -> ch.isDigit() }.take(PinValidator.MAX_DIGITS)
                        pinError = null
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("verify_pin_input"),
                    label = { Text("Vault PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    singleLine = true,
                    isError = pinError != null,
                    supportingText = pinError?.let { err ->
                        {
                            Text(
                                err,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.testTag("verify_pin_error")
                            )
                        }
                    }
                )
            }
        },
        confirmButton = {
            Button(
                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                modifier = Modifier
                    .pressPop3D(shape = RoundedCornerShape(14.dp))
                    .testTag("verify_pin_confirm_button"),
                onClick = {
                    if (securityPreferences.isLockedOut()) {
                        pinError = "Temporary lockout active. Try again later."
                        return@Button
                    }
                    if (enteredPin.isEmpty()) {
                        pinError = "Enter your Vault PIN."
                        return@Button
                    }
                    if (securityPreferences.verifyVaultPin(enteredPin)) {
                        enteredPin = ""
                        pinError = null
                        onPinVerified()
                    } else {
                        enteredPin = ""
                        pinError = "Incorrect Vault PIN."
                    }
                }
            ) {
                Text("Confirm")
            }
        },
        dismissButton = {
            TextButton(
                modifier = Modifier
                    .pressPop3D(shape = RoundedCornerShape(14.dp))
                    .testTag("verify_pin_cancel_button"),
                onClick = onDismiss
            ) {
                Text("Cancel")
            }
        }
    )
}
