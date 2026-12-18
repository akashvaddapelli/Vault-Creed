package com.example.ui.vault.password

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.example.data.SecurityPreferences
import com.example.data.model.VaultItemPayload
import com.example.data.vault.password.PasswordCollection
import com.example.data.vault.password.PasswordExpiry
import com.example.data.vault.password.PasswordHistoryEntry
import com.example.security.SessionManager
import com.example.security.refreshVaultSessionOnInteraction
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Secure Password Detail Dialog.
 * Security Features:
 * - Enforces FLAG_SECURE on the dialog window
 * - Masked password field (••••••••) by default
 * - Temporary reveal for 15 seconds with visual countdown progress bar
 * - Auto-clear clipboard integration
 * - Reused password warning banner
 * - Historical encrypted password entries viewer
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PasswordDetailModal(
    item: VaultItemPayload.Password,
    decryptedPassword: String?,
    isRevealed: Boolean,
    decryptedHistory: List<Pair<PasswordHistoryEntry, String>> = emptyList(),
    isReused: Boolean = false,
    onRevealRequested: () -> Unit,
    onHideRequested: () -> Unit,
    onLoadHistoryRequested: () -> Unit,
    onCopyWithAutoClear: (label: String, textToCopy: String) -> Unit,
    onEditRequested: () -> Unit,
    onDeleteRequested: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val sessionManager = remember(context) { SessionManager.getInstance(context.applicationContext) }
    val securityPreferences = remember(context) { SecurityPreferences(context.applicationContext) }
    val settingsViewModel: com.example.ui.settings.SettingsViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
        factory = com.example.ui.settings.SettingsViewModel.Factory(context.applicationContext)
    )
    val requirePinSensitive by settingsViewModel.requirePinForSensitive.collectAsState()
    var remainingSeconds by remember { mutableStateOf(15) }
    var isHistoryExpanded by remember { mutableStateOf(false) }
    var pendingPinAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    // Auto-hide countdown timer for temporary password reveal (15s default)
    LaunchedEffect(isRevealed) {
        if (isRevealed) {
            remainingSeconds = 15
            while (remainingSeconds > 0) {
                delay(1000L)
                remainingSeconds--
            }
            onHideRequested()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onHideRequested()
        }
    }

    val collections = remember(item.collectionsJson) {
        PasswordCollection.parseCollectionsJson(item.collectionsJson)
    }

    val expiryStatus = remember(item.metadata.modifiedAt, item.expiryIntervalDays) {
        PasswordExpiry.calculateStatus(item.metadata.modifiedAt, item.expiryIntervalDays)
    }

    Dialog(
        onDismissRequest = {
            onHideRequested()
            onClose()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.88f)
                .clip(RoundedCornerShape(24.dp))
                .refreshVaultSessionOnInteraction(sessionManager) {
                    securityPreferences.sessionTimeoutSeconds
                }
                .testTag("password_detail_dialog"),
            color = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            border = BorderStroke(1.dp, SoftDivider)
        ) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = {
                            Text(
                                text = "Credential Details",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                        },
                        navigationIcon = {
                            IconButton(
                                onClick = {
                                    onHideRequested()
                                    onClose()
                                },
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("detail_close_button")
                            ) {
                                Icon(imageVector = Icons.Default.Close, contentDescription = "Close")
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = onEditRequested,
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("detail_edit_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = "Edit Credential",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                            IconButton(
                                onClick = onDeleteRequested,
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("detail_delete_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = "Move to Trash",
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    )
                }
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Reused Password Warning Banner
                    if (isReused) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = Color(0xFFFFEBEE),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE53935)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(14.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = Color(0xFFE53935),
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text(
                                    text = "This password is used across multiple accounts. Reusing passwords increases breach risks.",
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                    color = Color(0xFFD32F2F)
                                )
                            }
                        }
                    }

                    // Header Banner with Title & Category
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.VpnKey,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.metadata.title.ifEmpty { "Untitled Service" },
                                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Surface(
                                        shape = RoundedCornerShape(8.dp),
                                        color = MaterialTheme.colorScheme.secondaryContainer
                                    ) {
                                        Text(
                                            text = item.categoryName,
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "Strength: ${item.passwordStrength}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                    )
                                }
                            }
                        }
                    }

                    // Password Field Card with Auto-Hide Reveal Timer
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surface
                        )
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "PASSWORD",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 1.sp
                                    ),
                                    color = MaterialTheme.colorScheme.primary
                                )

                                if (isRevealed) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.errorContainer
                                    ) {
                                        Text(
                                            text = "Auto-hiding in ${remainingSeconds}s",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                val passwordText = if (isRevealed && !decryptedPassword.isNullOrEmpty()) {
                                    decryptedPassword
                                } else {
                                    "••••••••••••••••"
                                }

                                Text(
                                    text = passwordText,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = if (isRevealed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.weight(1f)
                                )

                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = {
                                            if (isRevealed) {
                                                onHideRequested()
                                            } else if (requirePinSensitive) {
                                                pendingPinAction = { onRevealRequested() }
                                            } else {
                                                onRevealRequested()
                                            }
                                        },
                                        modifier = Modifier
                                            .pressPop3D(shape = CircleShape)
                                            .testTag("detail_toggle_reveal_button")
                                    ) {
                                        Icon(
                                            imageVector = if (isRevealed) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                                            contentDescription = if (isRevealed) "Hide Password" else "Reveal Password",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }

                                    IconButton(
                                        onClick = {
                                            val copyAction = {
                                                if (!decryptedPassword.isNullOrEmpty()) {
                                                    onCopyWithAutoClear("Password", decryptedPassword)
                                                } else {
                                                    onRevealRequested()
                                                }
                                            }
                                            if (requirePinSensitive) {
                                                pendingPinAction = copyAction
                                            } else {
                                                copyAction()
                                            }
                                        },
                                        modifier = Modifier
                                            .pressPop3D(shape = CircleShape)
                                            .testTag("detail_copy_password_button")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.ContentCopy,
                                            contentDescription = "Copy Password",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            }

                            if (isRevealed) {
                                Spacer(modifier = Modifier.height(8.dp))
                                LinearProgressIndicator(
                                    progress = { remainingSeconds / 15f },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }

                    // Username Card
                    if (item.username.isNotBlank()) {
                        DetailItemCard(
                            label = "USERNAME",
                            value = item.username,
                            icon = Icons.Default.Person,
                            onCopy = { onCopyWithAutoClear("Username", item.username) },
                            testTag = "detail_username_card"
                        )
                    }

                    // Email Card
                    if (item.email.isNotBlank()) {
                        DetailItemCard(
                            label = "EMAIL",
                            value = item.email,
                            icon = Icons.Default.Email,
                            onCopy = { onCopyWithAutoClear("Email", item.email) },
                            testTag = "detail_email_card"
                        )
                    }

                    // Website URL Card
                    if (item.websiteUrl.isNotBlank()) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                            border = BorderStroke(1.dp, SoftDivider),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                        ) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(
                                    text = "WEBSITE / APP URL",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 1.sp
                                    ),
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = item.websiteUrl,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f)
                                    )

                                    Row {
                                        IconButton(
                                            onClick = { onCopyWithAutoClear("Website URL", item.websiteUrl) },
                                            modifier = Modifier.pressPop3D(shape = CircleShape)
                                        ) {
                                            Icon(imageVector = Icons.Outlined.ContentCopy, contentDescription = "Copy URL")
                                        }

                                        IconButton(
                                            onClick = {
                                                try {
                                                    val url = if (!item.websiteUrl.startsWith("http://") && !item.websiteUrl.startsWith("https://")) {
                                                        "https://${item.websiteUrl}"
                                                    } else item.websiteUrl
                                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                                    context.startActivity(intent)
                                                } catch (_: Exception) {}
                                            },
                                            modifier = Modifier
                                                .pressPop3D(shape = CircleShape)
                                                .testTag("detail_open_url_button")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.OpenInNew,
                                                contentDescription = "Open Website",
                                                tint = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Collections
                    if (collections.isNotEmpty()) {
                        Column {
                            Text(
                                text = "COLLECTIONS",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                collections.forEach { col ->
                                    SuggestionChip(
                                        onClick = {},
                                        elevation = SuggestionChipDefaults.suggestionChipElevation(
                                            elevation = 0.dp,
                                            pressedElevation = 0.dp,
                                            focusedElevation = 0.dp,
                                            hoveredElevation = 0.dp,
                                            draggedElevation = 0.dp,
                                            disabledElevation = 0.dp
                                        ),
                                        border = SuggestionChipDefaults.suggestionChipBorder(enabled = true, borderColor = SoftDivider),
                                        modifier = Modifier.pressPop3D(shape = CircleShape),
                                        label = { Text(col, style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                        }
                    }

                    // Password History Section
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Default.History,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "PASSWORD HISTORY",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 1.sp
                                        ),
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }

                                TextButton(
                                    onClick = {
                                        if (isHistoryExpanded) {
                                            isHistoryExpanded = false
                                        } else {
                                            val showHistory = {
                                                onLoadHistoryRequested()
                                                isHistoryExpanded = true
                                            }
                                            if (requirePinSensitive) {
                                                pendingPinAction = showHistory
                                            } else {
                                                showHistory()
                                            }
                                        }
                                    },
                                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(12.dp))
                                ) {
                                    Text(if (isHistoryExpanded) "Hide History" else "View History")
                                }
                            }

                            AnimatedVisibility(visible = isHistoryExpanded) {
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 10.dp)
                                ) {
                                    if (decryptedHistory.isEmpty()) {
                                        Text(
                                            text = "No previous password history available.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.outline
                                        )
                                    } else {
                                        decryptedHistory.forEach { (entry, decryptedOldPass) ->
                                            val formattedTime = SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault()).format(Date(entry.timestamp))
                                            Surface(
                                                shape = RoundedCornerShape(10.dp),
                                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                                border = BorderStroke(1.dp, SoftDivider),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    modifier = Modifier.padding(10.dp)
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(
                                                            text = decryptedOldPass,
                                                            style = MaterialTheme.typography.bodyMedium.copy(
                                                                fontFamily = FontFamily.Monospace,
                                                                fontWeight = FontWeight.Bold
                                                            )
                                                        )
                                                        Text(
                                                            text = "$formattedTime • ${entry.reason}",
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = MaterialTheme.colorScheme.outline
                                                        )
                                                    }
                                                    IconButton(
                                                        onClick = {
                                                            if (requirePinSensitive) {
                                                                pendingPinAction = { onCopyWithAutoClear("Previous Password", decryptedOldPass) }
                                                            } else {
                                                                onCopyWithAutoClear("Previous Password", decryptedOldPass)
                                                            }
                                                        },
                                                        modifier = Modifier.pressPop3D(shape = CircleShape)
                                                    ) {
                                                        Icon(imageVector = Icons.Outlined.ContentCopy, contentDescription = "Copy")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Security Specifications Footer
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        color = MaterialTheme.colorScheme.surface
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "AES-256-GCM Encrypted • Expiry: ${expiryStatus.label}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.outline,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (pendingPinAction != null) {
        com.example.ui.vault.VerifyVaultPinDialog(
            title = "Verify Vault PIN",
            subtitle = "Enter your Vault PIN to confirm sensitive action.",
            onDismiss = { pendingPinAction = null },
            onPinVerified = {
                val action = pendingPinAction
                pendingPinAction = null
                action?.invoke()
            }
        )
    }
}

@Composable
private fun DetailItemCard(
    label: String,
    value: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onCopy: () -> Unit,
    testTag: String
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag),
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(1.dp, SoftDivider),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp
                        ),
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = value,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            IconButton(
                onClick = onCopy,
                modifier = Modifier.pressPop3D(shape = CircleShape)
            ) {
                Icon(
                    imageVector = Icons.Outlined.ContentCopy,
                    contentDescription = "Copy $label"
                )
            }
        }
    }
}
