package com.example.ui.settings

import android.widget.Toast
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.webvault.WebVaultSecretSanitizer
import com.example.data.webvault.WebVaultSyncCoordinator
import com.example.domain.PinValidator
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBackClicked: () -> Unit,
    onRestoreCompleted: () -> Unit = onBackClicked,
    onRestoreDatabaseRebound: () -> Unit = {}
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()

    val autoLock by viewModel.autoLockTimeout.collectAsState()
    val sessionTimeout by viewModel.sessionTimeout.collectAsState()
    val clipboardClear by viewModel.clipboardClearTimeout.collectAsState()
    val appTheme by viewModel.appTheme.collectAsState()
    val gridSize by viewModel.gridSize.collectAsState()
    val requirePinSensitive by viewModel.requirePinForSensitive.collectAsState()

    val isBackupActive by viewModel.isBackupInProgress.collectAsState()
    val isRestoreActive by viewModel.isRestoreInProgress.collectAsState()
    val isPurgeActive by viewModel.isCachePurgeInProgress.collectAsState()
    val isStorageOperationActive = isBackupActive || isRestoreActive || isPurgeActive
    val webVaultSyncState by viewModel.webVaultSyncState.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.refreshWebVaultSyncFlags()
    }

    // Dialog state controllers
    var showPinChangeDialog by remember { mutableStateOf(false) }
    var showBackupDialog by remember { mutableStateOf(false) }
    var showBackupPinDialog by remember { mutableStateOf(false) }
    var showRestoreDialog by remember { mutableStateOf(false) }
    var showRecoveryCodePinDialog by remember { mutableStateOf(false) }
    var showDisplayCodesDialog by remember { mutableStateOf(false) }
    var showWebVaultConnectDialog by remember { mutableStateOf(false) }
    var generatedCodes by remember { mutableStateOf<List<String>>(emptyList()) }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Settings & Privacy", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(
                        onClick = onBackClicked,
                        modifier = Modifier.pressPop3D(shape = CircleShape)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(scrollState)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Section 1: Security & Autolock
            SettingsSectionHeader(title = "Security Settings", icon = Icons.Default.Security)
            
            SettingsSwitchRow(
                title = "Require PIN for Sensitive Actions",
                subtitle = "Re-validate PIN when viewing or exporting documents.",
                checked = requirePinSensitive,
                onCheckedChange = { viewModel.saveRequirePinForSensitive(it) },
                testTag = "settings_switch_sensitive_pin"
            )

            SettingsDropdownRow(
                title = "Auto-Lock Timeout",
                subtitle = "Automatically lock app when sent to the background.",
                currentValueName = formatTimeoutSeconds(autoLock),
                options = listOf(15, 30, 60, 120, 300),
                optionName = { formatTimeoutSeconds(it) },
                onOptionSelected = { viewModel.saveAutoLockTimeout(it) }
            )

            SettingsDropdownRow(
                title = "Decrypted Session Timeout",
                subtitle = "Release in-memory credentials and notes.",
                currentValueName = formatTimeoutSeconds(sessionTimeout),
                options = listOf(60, 300, 900, 1800, 3600),
                optionName = { formatTimeoutSeconds(it) },
                onOptionSelected = { viewModel.saveSessionTimeout(it) }
            )

            SettingsDropdownRow(
                title = "Clipboard Auto-Clear",
                subtitle = "Erase copied passwords or tokens automatically.",
                currentValueName = formatTimeoutSeconds(clipboardClear),
                options = listOf(10, 30, 60, 120, 0),
                optionName = { formatTimeoutSeconds(it) },
                onOptionSelected = { viewModel.saveClipboardClearTimeout(it) }
            )

            SettingsActionRow(
                title = "Change Vault PIN",
                subtitle = "Update your local master authorization code.",
                actionLabel = "Modify",
                onClick = { showPinChangeDialog = true },
                testTag = "settings_action_change_pin"
            )

            SettingsActionRow(
                title = "Generate New Recovery Codes",
                subtitle = "Create 5 new single-use recovery codes. Replaces existing codes.",
                actionLabel = "Generate",
                onClick = { showRecoveryCodePinDialog = true },
                testTag = "settings_generate_recovery_codes_btn"
            )

            Divider()

            // Section 2: Appearance
            SettingsSectionHeader(title = "Appearance Settings", icon = Icons.Default.Palette)

            SettingsDropdownRow(
                title = "Application Theme",
                subtitle = "Visual palette profile for home and dashboard.",
                currentValueName = appTheme.lowercase().capitalize(),
                options = listOf("SYSTEM", "LIGHT", "DARK"),
                optionName = { it.lowercase().capitalize() },
                onOptionSelected = { viewModel.saveAppTheme(it) }
            )

            SettingsDropdownRow(
                title = "Vault Grid Size",
                subtitle = "Change how many columns are shown in vaults.",
                currentValueName = "${SettingsViewModel.computeColumnCount(gridSize)} Columns",
                options = listOf(2, 3, 4, 5),
                optionName = { "$it Col" },
                onOptionSelected = { viewModel.saveGridSize(it) }
            )

            Divider()

            // Section 3: Storage & Cleaners
            SettingsSectionHeader(title = "Storage Management", icon = Icons.Default.Storage)

            SettingsActionRow(
                title = "Purge Decryption Caches",
                subtitle = "Delete temporary image, pdf, and export file caches.",
                actionLabel = if (isPurgeActive) "Purging..." else "Purge",
                enabled = !isStorageOperationActive,
                testTag = "settings_purge_caches_btn",
                onClick = {
                    viewModel.clearCaches { res ->
                        if (res.isSuccess) {
                            Toast.makeText(context, "Caches successfully cleared", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(
                                context,
                                res.exceptionOrNull()?.message ?: "Cache purge blocked during active backup or restore.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            )

            SettingsActionRow(
                title = "Safely Clear Clipboard",
                subtitle = "Manually zero-out the system clipboard content.",
                actionLabel = "Clear",
                onClick = {
                    val res = viewModel.clearClipboard(context)
                    if (res.isSuccess) {
                        Toast.makeText(context, "Clipboard cleared safely", Toast.LENGTH_SHORT).show()
                    }
                }
            )

            Divider()

            // Section 4: Backup & Recovery (Parts 8 & 9)
            SettingsSectionHeader(title = "Backup & Recovery", icon = Icons.Default.Backup)

            if (isBackupActive || isRestoreActive) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    Spacer(modifier = Modifier.width(12.dp))
                    Text("Processing secure storage operation...")
                }
            } else {
                SettingsActionRow(
                    title = "Export Secure Backup",
                    subtitle = "Saves password-protected encrypted zip of entire vault.",
                    actionLabel = "Backup",
                    enabled = !isStorageOperationActive,
                    onClick = {
                        if (requirePinSensitive) {
                            showBackupPinDialog = true
                        } else {
                            showBackupDialog = true
                        }
                    },
                    testTag = "settings_export_backup_btn"
                )

                SettingsActionRow(
                    title = "Import & Restore Backup",
                    subtitle = "Restore database and payloads from a previous zip backup.",
                    actionLabel = "Restore",
                    enabled = !isStorageOperationActive,
                    onClick = { showRestoreDialog = true },
                    testTag = "settings_import_restore_btn"
                )
            }

            Divider()

            // Section 5: Website Drive sync
            SettingsSectionHeader(title = "Website Drive sync", icon = Icons.Default.CloudUpload)

            if (!webVaultSyncState.hasApiKey) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, SoftDivider),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("webvault_missing_api_key_banner")
                ) {
                    Text(
                        text = "Add WEB_FIREBASE_API_KEY in AI Studio Secrets",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, SoftDivider),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val lastSyncFormatted = remember(webVaultSyncState.lastSyncEpochMs) {
                        val ts = webVaultSyncState.lastSyncEpochMs
                        if (ts == null) {
                            "Never"
                        } else {
                            SimpleDateFormat("MMM d, yyyy HH:mm", Locale.getDefault()).format(Date(ts))
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Status",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = when {
                                webVaultSyncState.isSyncing -> "Syncing..."
                                webVaultSyncState.isConnected && webVaultSyncState.isPausedForDriveReconnect ->
                                    "Paused — Drive needs reconnecting"
                                webVaultSyncState.isConnected -> "Connected"
                                else -> "Not connected"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = when {
                                webVaultSyncState.isPausedForDriveReconnect -> MaterialTheme.colorScheme.error
                                webVaultSyncState.isConnected -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.testTag("webvault_sync_status_text")
                        )
                    }

                    if (webVaultSyncState.isConnected) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Website email",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = webVaultSyncState.connectedEmail?.takeIf { it.isNotBlank() } ?: "Connected account",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.testTag("webvault_account_email_text")
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Last sync",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = lastSyncFormatted,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.testTag("webvault_last_sync_text")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Pending uploads",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${webVaultSyncState.pendingUploadCount}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.testTag("webvault_pending_uploads_text")
                        )
                    }

                    val otherPending = (webVaultSyncState.pendingCount - webVaultSyncState.pendingUploadCount).coerceAtLeast(0)
                    if (otherPending > 0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Other pending actions",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "$otherPending",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.testTag("webvault_pending_count_text")
                            )
                        }
                    }

                    val statusNotice = when {
                        webVaultSyncState.isPausedForDriveReconnect ->
                            WebVaultSyncCoordinator.DRIVE_RECONNECT_MESSAGE
                        webVaultSyncState.waitingServerUpdateCount > 0 ->
                            WebVaultSyncCoordinator.WAITING_SERVER_UPDATE_MESSAGE
                        !webVaultSyncState.lastError.isNullOrBlank() ->
                            WebVaultSecretSanitizer.sanitizeMessage(webVaultSyncState.lastError)
                        else -> null
                    }
                    if (statusNotice != null) {
                        Text(
                            text = statusNotice,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("webvault_sync_notice_text")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                    ) {
                        if (!webVaultSyncState.isConnected) {
                            Button(
                                onClick = { showWebVaultConnectDialog = true },
                                enabled = webVaultSyncState.hasApiKey && !webVaultSyncState.isSyncing,
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .pressPop3D(shape = RoundedCornerShape(12.dp), enabled = webVaultSyncState.hasApiKey && !webVaultSyncState.isSyncing)
                                    .testTag("webvault_connect_btn")
                            ) {
                                Text("Connect")
                            }
                        } else {
                            OutlinedButton(
                                onClick = { viewModel.disconnectWebVault() },
                                enabled = !webVaultSyncState.isSyncing,
                                border = BorderStroke(1.dp, SoftDivider),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .pressPop3D(shape = RoundedCornerShape(12.dp), enabled = !webVaultSyncState.isSyncing)
                                    .testTag("webvault_disconnect_btn")
                            ) {
                                Text("Disconnect")
                            }
                            Button(
                                onClick = { viewModel.syncWebVaultNow() },
                                enabled = !webVaultSyncState.isSyncing,
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .pressPop3D(shape = RoundedCornerShape(12.dp), enabled = !webVaultSyncState.isSyncing)
                                    .testTag("webvault_sync_now_btn")
                            ) {
                                Text(if (webVaultSyncState.isSyncing) "Syncing..." else "Sync now")
                            }
                        }
                    }
                }
            }
        }
    }

    // PIN Change Dialog
    if (showPinChangeDialog) {
        var oldPin by remember { mutableStateOf("") }
        var newPin by remember { mutableStateOf("") }
        var confirmPin by remember { mutableStateOf("") }
        var pinError by remember { mutableStateOf<String?>(null) }

        fun closeAndClearPinDialog() {
            oldPin = ""
            newPin = ""
            confirmPin = ""
            pinError = null
            showPinChangeDialog = false
        }

        AlertDialog(
            onDismissRequest = { closeAndClearPinDialog() },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            title = { Text("Change Vault PIN", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter old and new PIN details below.", style = MaterialTheme.typography.bodySmall)
                    
                    OutlinedTextField(
                        value = oldPin,
                        onValueChange = {
                            oldPin = it.filter { ch -> ch.isDigit() }.take(PinValidator.MAX_DIGITS)
                            pinError = null
                        },
                        modifier = Modifier.testTag("settings_old_pin_input"),
                        label = { Text("Old Vault PIN") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = newPin,
                        onValueChange = {
                            newPin = it.filter { ch -> ch.isDigit() }.take(PinValidator.MAX_DIGITS)
                            pinError = null
                        },
                        modifier = Modifier.testTag("settings_new_pin_input"),
                        label = { Text("New PIN (${PinValidator.MIN_DIGITS}-${PinValidator.MAX_DIGITS} digits)") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        supportingText = {
                            Text("${newPin.length}/${PinValidator.MAX_DIGITS} digits")
                        },
                        singleLine = true,
                        isError = pinError != null
                    )
                    OutlinedTextField(
                        value = confirmPin,
                        onValueChange = {
                            confirmPin = it.filter { ch -> ch.isDigit() }.take(PinValidator.MAX_DIGITS)
                            pinError = null
                        },
                        modifier = Modifier.testTag("settings_confirm_pin_input"),
                        label = { Text("Confirm New PIN") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        singleLine = true
                    )

                    pinError?.let {
                        Text(
                            it,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.testTag("settings_pin_error_text")
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier
                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                        .testTag("settings_save_pin_button"),
                    onClick = {
                        val valErr = PinValidator.getPinError(newPin)
                        val confErr = PinValidator.getConfirmPinError(newPin, confirmPin)
                        if (valErr != null) {
                            pinError = valErr
                        } else if (confErr != null) {
                            pinError = confErr
                        } else {
                            val res = viewModel.changePin(oldPin, newPin)
                            if (res.isSuccess) {
                                Toast.makeText(context, "PIN successfully updated", Toast.LENGTH_SHORT).show()
                                closeAndClearPinDialog()
                            } else {
                                oldPin = ""
                                pinError = res.exceptionOrNull()?.message ?: "Update failed."
                            }
                        }
                    }
                ) {
                    Text("Save PIN")
                }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier
                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                        .testTag("settings_cancel_pin_button"),
                    onClick = { closeAndClearPinDialog() }
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    // Generate New Recovery Codes - Verify PIN Dialog
    if (showRecoveryCodePinDialog) {
        var recoveryVaultPin by remember { mutableStateOf("") }
        var pinError by remember { mutableStateOf<String?>(null) }

        fun closeRecoveryPinDialog() {
            recoveryVaultPin = ""
            pinError = null
            showRecoveryCodePinDialog = false
        }

        AlertDialog(
            onDismissRequest = { closeRecoveryPinDialog() },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            title = { Text("Verify Vault PIN", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Enter your Vault PIN to generate new recovery codes.",
                        style = MaterialTheme.typography.bodySmall
                    )

                    OutlinedTextField(
                        value = recoveryVaultPin,
                        onValueChange = {
                            recoveryVaultPin = it.filter { ch -> ch.isDigit() }.take(PinValidator.MAX_DIGITS)
                            pinError = null
                        },
                        modifier = Modifier.testTag("settings_recovery_pin_input"),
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
                                    modifier = Modifier.testTag("settings_recovery_pin_error")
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
                        .testTag("settings_recovery_pin_confirm_button"),
                    onClick = {
                        val res = viewModel.regenerateRecoveryCodes(recoveryVaultPin)
                        if (res.isSuccess) {
                            generatedCodes = res.getOrThrow()
                            closeRecoveryPinDialog()
                            showDisplayCodesDialog = true
                        } else {
                            pinError = res.exceptionOrNull()?.message ?: "Incorrect Vault PIN."
                        }
                    }
                ) {
                    Text("Confirm")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { closeRecoveryPinDialog() },
                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    // Display New Recovery Codes Dialog
    if (showDisplayCodesDialog) {
        AlertDialog(
            onDismissRequest = {
                generatedCodes = emptyList()
                showDisplayCodesDialog = false
            },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            title = { Text("New Recovery Codes", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "Warning: Write down or securely store these 5 codes. They will only be displayed once. Each code can be used once to reset your PIN or authenticator. All old codes have been invalidated.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            for (index in generatedCodes.indices) {
                                Text(
                                    text = "${index + 1}.  ${generatedCodes[index]}",
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                    modifier = Modifier.testTag("settings_recovery_code_$index")
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier
                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                        .testTag("settings_recovery_codes_done_button"),
                    onClick = {
                        generatedCodes = emptyList()
                        showDisplayCodesDialog = false
                    }
                ) {
                    Text("Done")
                }
            }
        )
    }

    if (showBackupPinDialog) {
        com.example.ui.vault.VerifyVaultPinDialog(
            title = "Verify Vault PIN",
            subtitle = "Enter your Vault PIN before exporting backup.",
            onDismiss = { showBackupPinDialog = false },
            onPinVerified = {
                showBackupPinDialog = false
                showBackupDialog = true
            }
        )
    }

    // Export Backup Dialog
    if (showBackupDialog) {
        var backupPassword by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { if (!isStorageOperationActive) showBackupDialog = false },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            title = { Text("Export Secure Backup", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Set an optional backup password. This password derives a highly secure key using PBKDF2 to encrypt your backups.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = backupPassword,
                        onValueChange = { backupPassword = it },
                        label = { Text("Optional Backup Password") },
                        enabled = !isStorageOperationActive,
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = !isStorageOperationActive,
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp), enabled = !isStorageOperationActive),
                    onClick = {
                        val backupDir = File(context.getExternalFilesDir(null), "backups")
                        val backupFile = File(backupDir, "secure_vault_backup_${System.currentTimeMillis()}.zip")
                        viewModel.exportBackup(backupPassword, backupFile) { result ->
                            if (result.isSuccess) {
                                Toast.makeText(context, "Backup saved to: ${backupFile.name}", Toast.LENGTH_LONG).show()
                                showBackupDialog = false
                            } else {
                                Toast.makeText(context, "Backup failed: ${result.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                ) {
                    Text(if (isBackupActive) "Exporting..." else "Generate Backup")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isStorageOperationActive,
                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp), enabled = !isStorageOperationActive),
                    onClick = { showBackupDialog = false }
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    // Import Restore Dialog
    if (showRestoreDialog) {
        var restorePassword by remember { mutableStateOf("") }
        var selectedFileName by remember { mutableStateOf<String?>(null) }
        var backupFilesList by remember { mutableStateOf(emptyList<File>()) }

        LaunchedEffect(Unit) {
            val backupDir = File(context.getExternalFilesDir(null), "backups")
            if (backupDir.exists()) {
                backupFilesList = backupDir.listFiles()?.toList()?.filter { it.extension == "zip" } ?: emptyList()
            }
        }

        AlertDialog(
            onDismissRequest = { if (!isStorageOperationActive) showRestoreDialog = false },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            title = { Text("Import & Restore Vault", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Select a backup archive and type the decryption password to restore. WARNING: This replaces all current vault data.", style = MaterialTheme.typography.bodySmall)
                    
                    if (backupFilesList.isEmpty()) {
                        Text("No backup files found in external files directory backups/.", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                    } else {
                        var showFilesDropdown by remember { mutableStateOf(false) }
                        Box {
                            OutlinedButton(
                                enabled = !isStorageOperationActive,
                                border = BorderStroke(1.dp, SoftDivider),
                                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp), enabled = !isStorageOperationActive),
                                onClick = { showFilesDropdown = true }
                            ) {
                                Text(selectedFileName ?: "Choose Backup File")
                                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                            }
                            DropdownMenu(expanded = showFilesDropdown, onDismissRequest = { showFilesDropdown = false }) {
                                backupFilesList.forEach { file ->
                                    DropdownMenuItem(
                                        text = { Text(file.name) },
                                        onClick = {
                                            selectedFileName = file.name
                                            showFilesDropdown = false
                                        }
                                    )
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = restorePassword,
                        onValueChange = { restorePassword = it },
                        label = { Text("Decryption Password") },
                        enabled = !isStorageOperationActive,
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = selectedFileName != null && !isStorageOperationActive,
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier
                        .pressPop3D(shape = RoundedCornerShape(14.dp), enabled = selectedFileName != null && !isStorageOperationActive)
                        .testTag("restore_confirm_button"),
                    onClick = {
                        val fileName = selectedFileName ?: return@Button
                        val backupDir = File(context.getExternalFilesDir(null), "backups")
                        val fileToRestore = File(backupDir, fileName)
                        viewModel.importBackup(
                            password = restorePassword,
                            backupFile = fileToRestore,
                            onDatabaseRebound = onRestoreDatabaseRebound
                        ) { result ->
                            if (result.isSuccess) {
                                Toast.makeText(context, "Restore completed successfully! Restarting vault.", Toast.LENGTH_LONG).show()
                                showRestoreDialog = false
                                onRestoreCompleted()
                            } else {
                                Toast.makeText(context, "Restore failed: ${result.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                ) {
                    Text(if (isRestoreActive) "Restoring..." else "Restore Now")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isStorageOperationActive,
                    modifier = Modifier
                        .pressPop3D(shape = RoundedCornerShape(14.dp), enabled = !isStorageOperationActive)
                        .testTag("restore_cancel_button"),
                    onClick = { showRestoreDialog = false }
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    // Website Drive Sync Connect Dialog
    if (showWebVaultConnectDialog) {
        var accountEmail by remember { mutableStateOf("") }
        var accountPassword by remember { mutableStateOf("") }
        var vaultPassphrase by remember { mutableStateOf("") }
        var isConnecting by remember { mutableStateOf(false) }
        var connectError by remember { mutableStateOf<String?>(null) }

        fun closeAndClearConnectDialog() {
            accountEmail = ""
            accountPassword = ""
            vaultPassphrase = ""
            connectError = null
            showWebVaultConnectDialog = false
        }

        AlertDialog(
            onDismissRequest = { if (!isConnecting) closeAndClearConnectDialog() },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            title = { Text("Connect Website Drive sync", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Sign in to your website account and enter your website vault passphrase once. Only your encrypted refresh token and master key are saved.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = accountEmail,
                        onValueChange = {
                            accountEmail = it
                            connectError = null
                        },
                        label = { Text("Website Account Email") },
                        enabled = !isConnecting,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("webvault_email_input")
                    )
                    OutlinedTextField(
                        value = accountPassword,
                        onValueChange = {
                            accountPassword = it
                            connectError = null
                        },
                        label = { Text("Account Password") },
                        enabled = !isConnecting,
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("webvault_password_input")
                    )
                    OutlinedTextField(
                        value = vaultPassphrase,
                        onValueChange = {
                            vaultPassphrase = it
                            connectError = null
                        },
                        label = { Text("Website Vault Passphrase") },
                        enabled = !isConnecting,
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("webvault_passphrase_input")
                    )
                    connectError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("webvault_connect_error_text")
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !isConnecting && accountEmail.isNotBlank() && accountPassword.isNotEmpty() && vaultPassphrase.isNotEmpty(),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier
                        .pressPop3D(
                            shape = RoundedCornerShape(14.dp),
                            enabled = !isConnecting && accountEmail.isNotBlank() && accountPassword.isNotEmpty() && vaultPassphrase.isNotEmpty()
                        )
                        .testTag("webvault_connect_submit_btn"),
                    onClick = {
                        isConnecting = true
                        connectError = null
                        val passwordChars = accountPassword.toCharArray()
                        val passphraseChars = vaultPassphrase.toCharArray()
                        accountPassword = ""
                        vaultPassphrase = ""
                        viewModel.connectWebVault(
                            email = accountEmail.trim(),
                            passwordChars = passwordChars,
                            passphraseChars = passphraseChars
                        ) { res ->
                            isConnecting = false
                            if (res.isSuccess) {
                                Toast.makeText(context, "Website Drive sync connected", Toast.LENGTH_SHORT).show()
                                closeAndClearConnectDialog()
                            } else {
                                connectError = WebVaultSecretSanitizer.sanitizeMessage(
                                    res.exceptionOrNull()?.message,
                                    fallback = "Connection failed"
                                )
                            }
                        }
                    }
                ) {
                    Text(if (isConnecting) "Connecting..." else "Connect")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isConnecting,
                    modifier = Modifier
                        .pressPop3D(shape = RoundedCornerShape(14.dp), enabled = !isConnecting)
                        .testTag("webvault_connect_cancel_btn"),
                    onClick = { closeAndClearConnectDialog() }
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
fun SettingsSectionHeader(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String = ""
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
fun <T> SettingsDropdownRow(
    title: String,
    subtitle: String,
    currentValueName: String,
    options: List<T>,
    optionName: (T) -> String,
    onOptionSelected: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box {
            TextButton(
                onClick = { expanded = true },
                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(12.dp))
            ) {
                Text(currentValueName)
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(optionName(option)) },
                        onClick = {
                            onOptionSelected(option)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun SettingsActionRow(
    title: String,
    subtitle: String,
    actionLabel: String,
    onClick: () -> Unit,
    testTag: String = "",
    enabled: Boolean = true
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Button(
            onClick = onClick,
            enabled = enabled,
            elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
            modifier = Modifier
                .pressPop3D(shape = RoundedCornerShape(12.dp), enabled = enabled)
                .testTag(testTag),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(actionLabel)
        }
    }
}

fun formatTimeoutSeconds(seconds: Int): String {
    return when {
        seconds <= 0 -> "Never"
        seconds < 60 -> "$seconds Sec"
        seconds < 3600 -> "${seconds / 60} Min"
        else -> "${seconds / 3600} Hour"
    }
}
