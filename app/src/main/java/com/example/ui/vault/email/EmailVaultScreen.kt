package com.example.ui.vault.email

import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.model.BaseVaultItem

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmailVaultScreen(
    viewModel: EmailVaultViewModel,
    onBackClicked: () -> Unit
) {
    val emails by viewModel.emails.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val sortOption by viewModel.sortOption.collectAsState()
    val filterOption by viewModel.filterOption.collectAsState()
    val isTrashMode by viewModel.isTrashMode.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val statistics by viewModel.statistics.collectAsState()

    val selectedEmailId by viewModel.selectedEmailId.collectAsState()
    val activeEmailContent by viewModel.activeEmailContent.collectAsState()
    val activeAttachmentState by viewModel.activeAttachmentState.collectAsState()
    val decryptedSummaries by viewModel.decryptedSummaries.collectAsState()

    var showStatsDialog by remember { mutableStateOf(false) }
    var emailToDelete by remember { mutableStateOf<BaseVaultItem?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    // Dialog state for add/edit operations
    var showAddEditDialog by remember { mutableStateOf(false) }
    var showViewDialog by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        if (isTrashMode) "Recently deleted" else "Email Credentials Vault",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBackClicked,
                        modifier = Modifier.pressPop3D(shape = CircleShape)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(
                        onClick = { showStatsDialog = true },
                        modifier = Modifier.pressPop3D(shape = CircleShape)
                    ) {
                        Icon(Icons.Default.QueryStats, contentDescription = "Email Statistics")
                    }
                    IconButton(
                        onClick = { viewModel.setTrashMode(!isTrashMode) },
                        modifier = Modifier.pressPop3D(shape = CircleShape)
                    ) {
                        Icon(
                            imageVector = if (isTrashMode) Icons.Default.Inventory else Icons.Default.Delete,
                            contentDescription = if (isTrashMode) "Active Accounts" else "Recently deleted",
                            tint = if (isTrashMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            )
        },
        floatingActionButton = {
            if (!isTrashMode) {
                FloatingActionButton(
                    onClick = {
                        viewModel.selectEmail(null)
                        showAddEditDialog = true
                    },
                    shape = CircleShape,
                    elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    containerColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .pressPop3D(shape = CircleShape)
                        .testTag("add_email_fab")
                ) {
                    Icon(Icons.Default.Add, contentDescription = "Add Credentials")
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 8.dp)
        ) {
            // Informational banner
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, SoftDivider),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Email Vault Isolated Session",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "This module does NOT connect to POP3/IMAP/SMTP. It stores backup codes, passwords, and attachments strictly on-device.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        Icons.Default.VpnLock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            // Search Bar
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { viewModel.setSearchQuery(it) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Search emails by display name, provider, or tags...") },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp)
                    .testTag("email_search_field"),
                shape = RoundedCornerShape(24.dp),
                singleLine = true
            )

            // Filtering controls row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Sorting Selection Menu
                var showSortMenu by remember { mutableStateOf(false) }
                Box {
                    InputChip(
                        selected = true,
                        onClick = { showSortMenu = true },
                        label = { Text(sortOption.displayName) },
                        trailingIcon = { Icon(Icons.Default.ArrowDropDown, contentDescription = null) },
                        elevation = InputChipDefaults.inputChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier.pressPop3D(shape = RoundedCornerShape(8.dp))
                    )
                    DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                        EmailSortOption.values().forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.displayName) },
                                onClick = {
                                    viewModel.setSortOption(option)
                                    showSortMenu = false
                                }
                            )
                        }
                    }
                }

                // Filtering Selection Menu
                var showFilterMenu by remember { mutableStateOf(false) }
                Box {
                    InputChip(
                        selected = true,
                        onClick = { showFilterMenu = true },
                        label = { Text(filterOption.displayName) },
                        trailingIcon = { Icon(Icons.Default.FilterList, contentDescription = null) },
                        elevation = InputChipDefaults.inputChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier.pressPop3D(shape = RoundedCornerShape(8.dp))
                    )
                    DropdownMenu(expanded = showFilterMenu, onDismissRequest = { showFilterMenu = false }) {
                        EmailFilterOption.values().forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.displayName) },
                                onClick = {
                                    viewModel.setFilterOption(option)
                                    showFilterMenu = false
                                }
                            )
                        }
                    }
                }
            }

            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            } else if (emails.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            Icons.Default.AlternateEmail,
                            contentDescription = null,
                            modifier = Modifier.size(64.dp),
                            tint = MaterialTheme.colorScheme.outline
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = if (isTrashMode) "Recently deleted is empty." else "No email credentials found.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 300.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) {
                    items(emails, key = { it.id }) { email ->
                        val summary = decryptedSummaries[email.id]
                        EmailCard(
                            emailItem = email,
                            emailAddress = summary?.emailAddress ?: "",
                            provider = summary?.provider ?: "Generic",
                            attachmentCount = summary?.attachmentCount ?: 0,
                            onClick = {
                                if (isTrashMode) {
                                    emailToDelete = email
                                    showDeleteDialog = true
                                } else {
                                    viewModel.selectEmail(email.id)
                                    showViewDialog = true
                                }
                            },
                            onLongClick = {
                                emailToDelete = email
                                showDeleteDialog = true
                            },
                            onToggleFavorite = {
                                viewModel.toggleFavorite(email)
                            },
                            onTogglePin = {
                                viewModel.togglePin(email)
                            }
                        )
                    }
                }
            }
        }
    }

    // View Dialog
    if (showViewDialog && selectedEmailId != null) {
        val selectedEmailItem = emails.firstOrNull { it.id == selectedEmailId }
        if (selectedEmailItem != null) {
            ViewEmailCredentialsDialog(
                emailItem = selectedEmailItem,
                payload = activeEmailContent,
                onDismiss = {
                    showViewDialog = false
                    viewModel.selectEmail(null)
                },
                onAddAttachment = { uri, name ->
                    viewModel.addAttachmentToEmail(uri, name)
                },
                onDeleteAttachment = { attachId ->
                    viewModel.deleteAttachmentFromEmail(attachId)
                },
                onOpenAttachment = { attach ->
                    viewModel.openAttachment(attach)
                }
            )
        }
    }

    // Add / Edit Dialog
    if (showAddEditDialog) {
        val selectedEmailItem = emails.firstOrNull { it.id == selectedEmailId }
        AddEditEmailDialog(
            emailItem = selectedEmailItem,
            payload = activeEmailContent,
            onDismiss = {
                showAddEditDialog = false
                viewModel.selectEmail(null)
            },
            onSave = { name, address, prov, recMail, recPhone, codes, questions, url, noteContents, isFav, isPin ->
                viewModel.saveEmailAccount(
                    displayName = name,
                    emailAddress = address,
                    provider = prov,
                    recoveryEmail = recMail,
                    recoveryPhone = recPhone,
                    backupCodes = codes,
                    securityQuestions = questions,
                    website = url,
                    notes = noteContents,
                    isFavorite = isFav,
                    isPinned = isPin,
                    tags = selectedEmailItem?.tags ?: emptyList()
                )
            }
        )
    }

    // Statistics Modal
    if (showStatsDialog) {
        EmailStatisticsDialog(
            stats = statistics,
            onDismiss = { showStatsDialog = false }
        )
    }

    // Delete Confirmation
    if (showDeleteDialog && emailToDelete != null) {
        EmailDeleteConfirmationDialog(
            title = emailToDelete!!.title,
            isPermanent = isTrashMode,
            onConfirm = {
                val currentItem = emailToDelete
                if (currentItem != null) {
                    if (isTrashMode) {
                        viewModel.deleteEmailPermanently(currentItem.id)
                    } else {
                        viewModel.moveEmailToTrash(currentItem.id)
                    }
                }
                emailToDelete = null
                showDeleteDialog = false
            },
            onDismiss = {
                emailToDelete = null
                showDeleteDialog = false
            }
        )
    }

    // Secure In-Memory Attachment Viewer Modal
    activeAttachmentState?.let { viewerState ->
        SecureEmailAttachmentViewer(
            state = viewerState,
            onDismiss = { viewModel.dismissAttachmentViewer() }
        )
    }
}
