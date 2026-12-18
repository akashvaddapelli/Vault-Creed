package com.example.ui.vault.email

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.example.data.SecurityPreferences
import com.example.data.model.BaseVaultItem
import com.example.data.vault.email.model.EmailAttachment
import com.example.data.vault.email.model.EmailContentPayload
import com.example.data.vault.email.model.SecurityQuestionAnswer
import com.example.security.EnforceSecureWindowFlag
import com.example.security.SessionManager
import com.example.security.refreshVaultSessionOnInteraction
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D

import androidx.compose.foundation.layout.ExperimentalLayoutApi

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AddEditEmailDialog(
    emailItem: BaseVaultItem?,
    payload: EmailContentPayload?,
    onDismiss: () -> Unit,
    onSave: (
        displayName: String,
        emailAddress: String,
        provider: String,
        recoveryEmail: String,
        recoveryPhone: String,
        backupCodes: List<String>,
        securityQuestions: List<SecurityQuestionAnswer>,
        website: String,
        notes: String,
        isFavorite: Boolean,
        isPinned: Boolean
    ) -> Unit
) {
    var displayName by remember { mutableStateOf(emailItem?.title ?: "") }
    var emailAddress by remember { mutableStateOf(payload?.emailAddress ?: "") }
    var provider by remember { mutableStateOf(payload?.provider ?: "Google") }
    var recoveryEmail by remember { mutableStateOf(payload?.recoveryEmail ?: "") }
    var recoveryPhone by remember { mutableStateOf(payload?.recoveryPhone ?: "") }
    var website by remember { mutableStateOf(payload?.website ?: "") }
    var notes by remember { mutableStateOf(payload?.notes ?: "") }
    var isFavorite by remember { mutableStateOf(emailItem?.isFavorite ?: false) }
    var isPinned by remember { mutableStateOf(emailItem?.isPinned ?: false) }

    // Lists
    val backupCodes = remember { mutableStateListOf<String>().apply { addAll(payload?.backupCodes ?: emptyList()) } }
    val securityQuestions = remember { mutableStateListOf<SecurityQuestionAnswer>().apply { addAll(payload?.securityQuestions ?: emptyList()) } }

    // Input States for adding elements
    var newCode by remember { mutableStateOf("") }
    var newQuestion by remember { mutableStateOf("") }
    var newAnswer by remember { mutableStateOf("") }

    val providersList = listOf("Google", "Microsoft Outlook", "ProtonMail", "Yahoo!", "Apple iCloud", "Custom IMAP")

    val context = LocalContext.current
    val sessionManager = remember(context) { SessionManager.getInstance(context.applicationContext) }
    val securityPreferences = remember(context) { SecurityPreferences(context.applicationContext) }

    EnforceSecureWindowFlag("AddEditEmailDialog")

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .refreshVaultSessionOnInteraction(sessionManager) {
                    securityPreferences.sessionTimeoutSeconds
                },
            color = MaterialTheme.colorScheme.background
        ) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text(if (emailItem == null) "New Email Vault Entry" else "Edit Account Credentials") },
                        navigationIcon = {
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier.pressPop3D(shape = CircleShape)
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Cancel")
                            }
                        },
                        actions = {
                            TextButton(
                                onClick = {
                                    if (displayName.isBlank() || emailAddress.isBlank()) return@TextButton
                                    onSave(
                                        displayName,
                                        emailAddress,
                                        provider,
                                        recoveryEmail,
                                        recoveryPhone,
                                        backupCodes.toList(),
                                        securityQuestions.toList(),
                                        website,
                                        notes,
                                        isFavorite,
                                        isPinned
                                    )
                                    onDismiss()
                                },
                                enabled = displayName.isNotBlank() && emailAddress.isNotBlank(),
                                modifier = Modifier.pressPop3D(
                                    shape = RoundedCornerShape(12.dp),
                                    enabled = displayName.isNotBlank() && emailAddress.isNotBlank()
                                )
                            ) {
                                Text("Save", fontWeight = FontWeight.Bold)
                            }
                        }
                    )
                }
            ) { paddingValues ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(paddingValues)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    // Profile Block
                    OutlinedTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = { Text("Display / Account Name") },
                        placeholder = { Text("e.g. My Primary Gmail Account") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("email_display_name_input"),
                        singleLine = true
                    )

                    OutlinedTextField(
                        value = emailAddress,
                        onValueChange = { emailAddress = it },
                        label = { Text("Email Address") },
                        placeholder = { Text("e.g. example@gmail.com") },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("email_address_input"),
                        singleLine = true
                    )

                    // Provider Dropdown selection
                    var showProviderDropdown by remember { mutableStateOf(false) }
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = provider,
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Email Provider") },
                            trailingIcon = {
                                IconButton(
                                    onClick = { showProviderDropdown = true },
                                    modifier = Modifier.pressPop3D(shape = CircleShape)
                                ) {
                                    Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        DropdownMenu(
                            expanded = showProviderDropdown,
                            onDismissRequest = { showProviderDropdown = false },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            providersList.forEach { prov ->
                                DropdownMenuItem(
                                    text = { Text(prov) },
                                    onClick = {
                                        provider = prov
                                        showProviderDropdown = false
                                    }
                                )
                            }
                        }
                    }

                    // Security & Recovery Information Section
                    Text("Recovery & Security Information", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                    OutlinedTextField(
                        value = recoveryEmail,
                        onValueChange = { recoveryEmail = it },
                        label = { Text("Recovery Email") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    OutlinedTextField(
                        value = recoveryPhone,
                        onValueChange = { recoveryPhone = it },
                        label = { Text("Recovery Phone Number") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    OutlinedTextField(
                        value = website,
                        onValueChange = { website = it },
                        label = { Text("Provider Login URL") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )

                    // Backup Codes List Builder
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("Backup Codes / Recovery Keys", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = newCode,
                                    onValueChange = { newCode = it },
                                    label = { Text("Backup Code") },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Button(
                                    onClick = {
                                        if (newCode.isNotBlank()) {
                                            backupCodes.add(newCode.trim())
                                            newCode = ""
                                        }
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = "Add Code")
                                }
                            }

                            // Render Added code chips
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                backupCodes.forEachIndexed { idx, code ->
                                    InputChip(
                                        selected = true,
                                        onClick = { backupCodes.removeAt(idx) },
                                        label = { Text(code) },
                                        trailingIcon = { Icon(Icons.Default.Cancel, contentDescription = "Delete", modifier = Modifier.size(12.dp)) },
                                        elevation = InputChipDefaults.inputChipElevation(
                                            elevation = 0.dp,
                                            pressedElevation = 0.dp,
                                            focusedElevation = 0.dp,
                                            hoveredElevation = 0.dp,
                                            draggedElevation = 0.dp,
                                            disabledElevation = 0.dp
                                        ),
                                        modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))
                                    )
                                }
                            }
                        }
                    }

                    // Security Questions List Builder
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text("Security Questions & Answers", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)

                            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 8.dp)) {
                                OutlinedTextField(
                                    value = newQuestion,
                                    onValueChange = { newQuestion = it },
                                    label = { Text("Security Question") },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true
                                )
                                OutlinedTextField(
                                    value = newAnswer,
                                    onValueChange = { newAnswer = it },
                                    label = { Text("Answer") },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true
                                )
                                Button(
                                    onClick = {
                                        if (newQuestion.isNotBlank() && newAnswer.isNotBlank()) {
                                            securityQuestions.add(SecurityQuestionAnswer(newQuestion.trim(), newAnswer.trim()))
                                            newQuestion = ""
                                            newAnswer = ""
                                        }
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                    modifier = Modifier
                                        .align(Alignment.End)
                                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                                ) {
                                    Text("Add Question")
                                }
                            }

                            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 120.dp)) {
                                items(securityQuestions) { qa ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column {
                                            Text(qa.question, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                                            Text(qa.answer, style = MaterialTheme.typography.bodySmall)
                                        }
                                        IconButton(
                                            onClick = { securityQuestions.remove(qa) },
                                            modifier = Modifier.pressPop3D(shape = CircleShape)
                                        ) {
                                            Icon(Icons.Default.Delete, contentDescription = "Delete")
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Notes
                    OutlinedTextField(
                        value = notes,
                        onValueChange = { notes = it },
                        label = { Text("Secure Notes") },
                        placeholder = { Text("Add any non-structured sensitive credentials, login rules, server IPs, etc.") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3
                    )

                    // Flags
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = isPinned, onCheckedChange = { isPinned = it })
                            Text("Pin to Top", style = MaterialTheme.typography.bodyMedium)
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = isFavorite, onCheckedChange = { isFavorite = it })
                            Text("Mark as Favorite", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewEmailCredentialsDialog(
    emailItem: BaseVaultItem,
    payload: EmailContentPayload?,
    onDismiss: () -> Unit,
    onAddAttachment: (Uri, String) -> Unit,
    onDeleteAttachment: (String) -> Unit,
    onOpenAttachment: (EmailAttachment) -> Unit
) {
    var showSensitiveData by remember { mutableStateOf(false) } // Strict hide-reveal toggle for privacy

    val context = LocalContext.current
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let {
            val resolvedName = resolveAttachmentDisplayName(context, it)
                ?: "Attachment_${System.currentTimeMillis()}"
            onAddAttachment(it, resolvedName)
        }
    }

    val sessionManager = remember(context) { SessionManager.getInstance(context.applicationContext) }
    val securityPreferences = remember(context) { SecurityPreferences(context.applicationContext) }

    EnforceSecureWindowFlag("ViewEmailCredentialsDialog")

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .refreshVaultSessionOnInteraction(sessionManager) {
                    securityPreferences.sessionTimeoutSeconds
                },
            color = MaterialTheme.colorScheme.background
        ) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text(emailItem.title) },
                        navigationIcon = {
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier.pressPop3D(shape = CircleShape)
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Close")
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = { showSensitiveData = !showSensitiveData },
                                modifier = Modifier.pressPop3D(shape = CircleShape)
                            ) {
                                Icon(
                                    imageVector = if (showSensitiveData) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = "Toggle Visibility"
                                )
                            }
                        }
                    )
                }
            ) { paddingValues ->
                if (payload == null) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues)
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        // Header Profile Display
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                            border = BorderStroke(1.dp, SoftDivider),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                        ) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                                    Text("Account Username:", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
                                    ProviderBadge(payload.provider)
                                }
                                Text(
                                    text = if (showSensitiveData) payload.emailAddress else "••••••••••••••••••••••••",
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        // Recovery Information
                        Text("Recovery Profiles", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        
                        ListItem(
                            headlineContent = { Text("Recovery Email") },
                            supportingContent = { Text(if (showSensitiveData) payload.recoveryEmail.ifBlank { "None" } else "••••••••••••••••") },
                            leadingContent = { Icon(Icons.Default.MailOutline, contentDescription = null) }
                        )

                        ListItem(
                            headlineContent = { Text("Recovery Phone") },
                            supportingContent = { Text(if (showSensitiveData) payload.recoveryPhone.ifBlank { "None" } else "••••••••••••") },
                            leadingContent = { Icon(Icons.Default.Phone, contentDescription = null) }
                        )

                        if (payload.website.isNotBlank()) {
                            ListItem(
                                headlineContent = { Text("Provider Portal") },
                                supportingContent = { Text(payload.website) },
                                leadingContent = { Icon(Icons.Default.Language, contentDescription = null) }
                            )
                        }

                        // Backup Codes Section
                        Text("Backup Codes & Keys", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        if (payload.backupCodes.isEmpty()) {
                            Text("No backup codes stored.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
                        } else {
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(2),
                                modifier = Modifier.fillMaxWidth().heightIn(max = 100.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(payload.backupCodes) { code ->
                                    Surface(
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(1.dp, SoftDivider),
                                        shape = RoundedCornerShape(8.dp)
                                    ) {
                                        Text(
                                            text = if (showSensitiveData) code else "••••••••",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(12.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Security Questions Section
                        Text("Security Questions", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        if (payload.securityQuestions.isEmpty()) {
                            Text("No security questions configured.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                payload.securityQuestions.forEach { qa ->
                                    Card(
                                        modifier = Modifier.fillMaxWidth(),
                                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                                        border = BorderStroke(1.dp, SoftDivider),
                                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                                    ) {
                                        Column(modifier = Modifier.padding(12.dp)) {
                                            Text(qa.question, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                text = if (showSensitiveData) qa.answer else "••••••••••••",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Attachments Section
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Encrypted Attachments", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Button(
                                onClick = { filePicker.launch("*/*") },
                                shape = RoundedCornerShape(14.dp),
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                            ) {
                                Icon(Icons.Default.Add, contentDescription = "Add Attachment")
                            }
                        }

                        if (payload.attachments.isEmpty()) {
                            Text("No encrypted attachments found.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                payload.attachments.forEach { attach ->
                                    ListItem(
                                        modifier = Modifier
                                            .pressPop3D(shape = RoundedCornerShape(12.dp))
                                            .clickable { onOpenAttachment(attach) }
                                            .testTag("attachment_item_${attach.id}"),
                                        headlineContent = { Text(attach.filename) },
                                        supportingContent = { Text("${attach.sizeBytes} bytes • ${attach.mimeType}") },
                                        leadingContent = { Icon(Icons.Default.Attachment, contentDescription = null) },
                                        trailingContent = {
                                            Row {
                                                IconButton(
                                                    onClick = { onOpenAttachment(attach) },
                                                    modifier = Modifier
                                                        .pressPop3D(shape = CircleShape)
                                                        .testTag("open_attachment_${attach.id}")
                                                ) {
                                                    Icon(Icons.Default.OpenInNew, contentDescription = "Open")
                                                }
                                                IconButton(
                                                    onClick = { onDeleteAttachment(attach.id) },
                                                    modifier = Modifier
                                                        .pressPop3D(shape = CircleShape)
                                                        .testTag("delete_attachment_${attach.id}")
                                                ) {
                                                    Icon(Icons.Default.Delete, contentDescription = "Delete", tint = Color.Red)
                                                }
                                            }
                                        }
                                    )
                                }
                            }
                        }

                        // Notes section
                        if (payload.notes.isNotBlank()) {
                            Text("Notes & Rules", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, SoftDivider),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (showSensitiveData) payload.notes else "••••••••••••••••••••••••••••••••••••",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EmailStatisticsDialog(
    stats: EmailVaultStatistics,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Email Credentials Statistics") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Total Accounts Registered:", fontWeight = FontWeight.Bold)
                    Text("${stats.totalAccounts}")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Total Pinned Accounts:", fontWeight = FontWeight.Bold)
                    Text("${stats.pinnedCount}")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Total Favorites Accounts:", fontWeight = FontWeight.Bold)
                    Text("${stats.favoritesCount}")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Total Secure Attachments:", fontWeight = FontWeight.Bold)
                    Text("${stats.totalAttachments}")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Total Attachment Size:", fontWeight = FontWeight.Bold)
                    Text("${stats.totalAttachmentSizeBytes} Bytes")
                }

                if (stats.providerDistribution.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text("Provider Distribution:", fontWeight = FontWeight.Bold)
                    stats.providerDistribution.forEach { (prov, count) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("• $prov", style = MaterialTheme.typography.bodyMedium)
                            Text("$count account(s)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(12.dp))
            ) {
                Text("Close")
            }
        }
    )
}

@Composable
fun EmailDeleteConfirmationDialog(
    title: String,
    isPermanent: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text(if (isPermanent) "Delete Credentials Permanently" else "Move to Recently deleted") },
        text = {
            Text(
                if (isPermanent) {
                    "Are you sure you want to permanently delete \"$title\"? This action is IRREVERSIBLE and will permanently purge all credential backup codes, security questions, and nested encrypted file attachments."
                } else {
                    "Are you sure you want to move \"$title\" to Recently deleted? You can restore it anytime within the next 30 days."
                }
            )
        },
        confirmButton = {
            Button(
                onClick = {
                    onConfirm()
                    onDismiss()
                },
                shape = RoundedCornerShape(14.dp),
                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isPermanent) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                ),
                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
            ) {
                Text(if (isPermanent) "Delete" else "Move")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(12.dp))
            ) {
                Text("Cancel")
            }
        }
    )
}

private fun resolveAttachmentDisplayName(context: android.content.Context, uri: Uri): String? {
    return try {
        context.contentResolver.query(
            uri,
            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx != -1) cursor.getString(idx)?.takeIf { it.isNotBlank() } else null
            } else {
                null
            }
        }
    } catch (_: Exception) {
        null
    }
}
