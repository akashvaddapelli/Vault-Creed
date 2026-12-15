package com.example.ui.onboarding.steps

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun StepRecoveryCodes(
    recoveryCodes: List<String>,
    hasSavedRecoveryCodes: Boolean,
    onToggleSaved: (Boolean) -> Unit,
    onSubmit: () -> Unit
) {
    val context = LocalContext.current

    val coroutineScope = androidx.compose.runtime.rememberCoroutineScope()

    val copyAllCodes = {
        val securityPreferences = com.example.data.SecurityPreferences(context.applicationContext)
        val timeoutSeconds = securityPreferences.clipboardClearTimeoutSeconds
        val delayMs = com.example.ui.settings.SettingsViewModel.computeClipboardDelayMs(timeoutSeconds)
        val text = recoveryCodes.joinToString("\n")
        com.example.data.vault.password.ClipboardSecurityManager.copyToClipboardAndScheduleClear(
            context = context,
            label = "Android Helper Recovery Codes",
            sensitiveText = text,
            clearDelayMs = delayMs,
            scope = coroutineScope,
            onCleared = {}
        )
        val msg = if (timeoutSeconds > 0) "Recovery codes copied to clipboard (clears in ${timeoutSeconds}s)" else "Recovery codes copied to clipboard"
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
    }

    val shareCodes = {
        val text = "Android Helper Emergency Recovery Codes:\n\n" + recoveryCodes.joinToString("\n") +
                "\n\nStore these in a safe offline location."
        val sendIntent = Intent().apply {
            action = Intent.ACTION_SEND
            putExtra(Intent.EXTRA_TEXT, text)
            type = "text/plain"
        }
        val shareIntent = Intent.createChooser(sendIntent, "Share Recovery Codes")
        context.startActivity(shareIntent)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.Start,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = "Recovery Codes",
                style = MaterialTheme.typography.headlineMedium.copy(
                    fontWeight = FontWeight.Bold
                ),
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "These single-use emergency codes will allow you to regain access if you forget your Vault PIN or lose your authenticator device.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Copy & Share Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = copyAllCodes,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("copy_codes_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = "Copy Icon",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Copy All")
                }

                OutlinedButton(
                    onClick = shareCodes,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("share_codes_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = "Share Icon",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Share")
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Codes List Card
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                ),
                shape = RoundedCornerShape(20.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp)
                ) {
                    recoveryCodes.forEachIndexed { index, code ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Key,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = "Code #${index + 1}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Text(
                                text = code,
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 1.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        if (index < recoveryCodes.size - 1) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.15f)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Confirmation Checkbox
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked = hasSavedRecoveryCodes,
                    onCheckedChange = onToggleSaved,
                    modifier = Modifier.testTag("saved_codes_checkbox")
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "I have safely stored and saved these emergency recovery codes.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = onSubmit,
            enabled = hasSavedRecoveryCodes,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .testTag("continue_codes_button"),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                text = "Continue",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}
