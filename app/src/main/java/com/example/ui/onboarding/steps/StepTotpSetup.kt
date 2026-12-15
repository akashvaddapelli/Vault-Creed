package com.example.ui.onboarding.steps

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.security.QrCodeGenerator
import com.example.security.TotpManager

@Composable
fun StepTotpSetup(
    accountEmail: String,
    totpSecret: String,
    verificationCode: String,
    errorMessage: String?,
    isVerified: Boolean,
    onCodeChanged: (String) -> Unit,
    onVerify: () -> Unit
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()

    // Generate QR Code bitmap
    val qrBitmap by remember(totpSecret, accountEmail) {
        mutableStateOf(
            run {
                val emailToUse = if (accountEmail.isBlank()) "user@androidhelper.app" else accountEmail
                val uri = TotpManager.generateOtpAuthUri(emailToUse, totpSecret)
                val matrix = QrCodeGenerator.encodeToMatrix(uri)
                QrCodeGenerator.renderToBitmap(matrix, pixelSize = 480)
            }
        )
    }

    val coroutineScope = rememberCoroutineScope()

    val copySecretKey = {
        val securityPreferences = com.example.data.SecurityPreferences(context.applicationContext)
        val timeoutSeconds = securityPreferences.clipboardClearTimeoutSeconds
        val delayMs = com.example.ui.settings.SettingsViewModel.computeClipboardDelayMs(timeoutSeconds)
        com.example.data.vault.password.ClipboardSecurityManager.copyToClipboardAndScheduleClear(
            context = context,
            label = "Authenticator Secret Key",
            sensitiveText = totpSecret,
            clearDelayMs = delayMs,
            scope = coroutineScope,
            onCleared = {}
        )
        val msg = if (timeoutSeconds > 0) "Secret key copied to clipboard (clears in ${timeoutSeconds}s)" else "Secret key copied to clipboard"
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp)
            .verticalScroll(scrollState),
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column {
            Text(
                text = "Microsoft Authenticator Setup",
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold
                ),
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Secure your account with two-factor authentication (2FA) using Microsoft Authenticator or any TOTP app.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(20.dp))

            // Instructions Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                ),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Instructions:",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "1. Open Microsoft Authenticator on your phone\n" +
                                "2. Tap '+' -> Add Other / Work or Personal Account\n" +
                                "3. Scan this QR code or manually enter the key\n" +
                                "4. Enter the 6-digit code shown in the app below",
                        style = MaterialTheme.typography.bodyMedium,
                        lineHeight = 22.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // QR Code Container Card
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight(),
                colors = CardDefaults.cardColors(
                    containerColor = Color.White
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = "Authenticator QR Code",
                        modifier = Modifier.size(200.dp)
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = "Key: $totpSecret",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold
                        ),
                        color = Color.Black
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    TextButton(
                        onClick = copySecretKey,
                        modifier = Modifier.testTag("copy_secret_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy Icon",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Copy Secret Key",
                            color = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Code Entry Field
            OutlinedTextField(
                value = verificationCode,
                onValueChange = onCodeChanged,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("totp_code_input"),
                label = { Text("6-Digit Verification Code") },
                placeholder = { Text("123456") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Security,
                        contentDescription = "Security Code Icon"
                    )
                },
                trailingIcon = {
                    if (isVerified) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = "Verified Icon",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                isError = errorMessage != null,
                supportingText = {
                    if (errorMessage != null) {
                        Text(
                            text = errorMessage,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    } else if (isVerified) {
                        Text(
                            text = "Authenticator verified successfully!",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(
                    onDone = { onVerify() }
                ),
                shape = RoundedCornerShape(16.dp)
            )

            Spacer(modifier = Modifier.height(24.dp))
        }

        Button(
            onClick = onVerify,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .testTag("verify_totp_button"),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                text = if (isVerified) "Continue" else "Verify & Continue",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
