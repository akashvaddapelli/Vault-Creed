package com.example.ui.vault.password

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.HealthAndSafety
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.VaultItemPayload
import com.example.data.vault.password.PasswordCategory

/**
 * Main Screen for Password Vault Management.
 * Features:
 * - Search & Filter bar for credentials metadata
 * - Category and Collection filter chips
 * - Health Dashboard Sheet launcher
 * - Password reuse warning indicators
 * - Multi-selection bulk operations
 * - Integration with PasswordDetailModal & PasswordEditorDialog
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PasswordVaultScreen(
    viewModel: PasswordVaultViewModel,
    onBackClicked: () -> Unit
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val tabMode by viewModel.tabMode.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val selectedSort by viewModel.selectedSort.collectAsState()
    val selectedFilter by viewModel.selectedFilter.collectAsState()
    val selectedCategory by viewModel.selectedCategory.collectAsState()
    val selectedCollection by viewModel.selectedCollection.collectAsState()
    val selectedIds by viewModel.selectedItemIds.collectAsState()
    val isSelectionMode by viewModel.isSelectionMode.collectAsState()

    val selectedDetailItem by viewModel.selectedDetailItem.collectAsState()
    val decryptedPassword by viewModel.decryptedPassword.collectAsState()
    val isPasswordRevealed by viewModel.isPasswordRevealed.collectAsState()
    val decryptedHistory by viewModel.decryptedHistory.collectAsState()
    val userNotice by viewModel.userNotice.collectAsState()

    var isSearchExpanded by remember { mutableStateOf(false) }
    var isSortMenuExpanded by remember { mutableStateOf(false) }
    var showHealthDashboard by remember { mutableStateOf(false) }
    var showEditorDialog by remember { mutableStateOf(false) }
    var editingItem by remember { mutableStateOf<VaultItemPayload.Password?>(null) }

    var confirmDialogAction by remember { mutableStateOf<String?>(null) }
    val settingsViewModel: com.example.ui.settings.SettingsViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
        factory = com.example.ui.settings.SettingsViewModel.Factory(context.applicationContext)
    )
    val requirePinSensitive by settingsViewModel.requirePinForSensitive.collectAsState()
    var pendingExportAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    BackHandler(
        enabled = (isSelectionMode || isSearchExpanded) &&
            selectedDetailItem == null &&
            !showEditorDialog &&
            !showHealthDashboard &&
            confirmDialogAction == null
    ) {
        if (isSelectionMode) {
            viewModel.clearSelection()
        } else if (isSearchExpanded) {
            isSearchExpanded = false
            viewModel.setSearchQuery("")
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(userNotice) {
        userNotice?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearNotice()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (isSearchExpanded) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { viewModel.setSearchQuery(it) },
                            placeholder = { Text("Search website, email, notes...") },
                            singleLine = true,
                            trailingIcon = {
                                IconButton(
                                    onClick = {
                                        viewModel.setSearchQuery("")
                                        isSearchExpanded = false
                                    },
                                    modifier = Modifier.pressPop3D(shape = CircleShape)
                                ) {
                                    Icon(imageVector = Icons.Default.Clear, contentDescription = "Close search")
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .testTag("password_search_input")
                        )
                    } else if (isSelectionMode) {
                        Text(
                            text = "${selectedIds.size} Selected",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.VpnKey,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Password Vault",
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (isSelectionMode) {
                                viewModel.clearSelection()
                            } else {
                                onBackClicked()
                            }
                        },
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .testTag("password_vault_back_button")
                    ) {
                        Icon(
                            imageVector = if (isSelectionMode) Icons.Default.Close else Icons.Default.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                },
                actions = {
                    if (!isSearchExpanded && !isSelectionMode) {
                        // Health Dashboard Launcher
                        IconButton(
                            onClick = {
                                viewModel.logHealthCheckPerformed()
                                showHealthDashboard = true
                            },
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .testTag("health_dashboard_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.HealthAndSafety,
                                contentDescription = "Password Health & Insights",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }

                        IconButton(
                            onClick = { isSearchExpanded = true },
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .testTag("password_vault_search_button")
                        ) {
                            Icon(imageVector = Icons.Default.Search, contentDescription = "Search")
                        }

                        Box {
                            IconButton(
                                onClick = { isSortMenuExpanded = true },
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("password_vault_sort_button")
                            ) {
                                Icon(imageVector = Icons.Default.Sort, contentDescription = "Sort")
                            }

                            DropdownMenu(
                                expanded = isSortMenuExpanded,
                                onDismissRequest = { isSortMenuExpanded = false }
                            ) {
                                PasswordSortOption.values().forEach { option ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = option.label,
                                                fontWeight = if (selectedSort == option) FontWeight.Bold else FontWeight.Normal
                                            )
                                        },
                                        onClick = {
                                            viewModel.setSortOption(option)
                                            isSortMenuExpanded = false
                                        },
                                        leadingIcon = {
                                            if (selectedSort == option) {
                                                Icon(imageVector = Icons.Default.Check, contentDescription = null)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            if (tabMode == PasswordTabMode.ACTIVE_VAULT && !isSelectionMode) {
                FloatingActionButton(
                    onClick = {
                        editingItem = null
                        showEditorDialog = true
                    },
                    shape = CircleShape,
                    elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier
                        .pressPop3D(shape = CircleShape)
                        .testTag("add_password_fab"),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ) {
                    Icon(imageVector = Icons.Default.Add, contentDescription = "Add Password Credential")
                }
            }
        },
        bottomBar = {
            if (isSelectionMode) {
                Surface(
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    border = BorderStroke(1.dp, SoftDivider),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceAround,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (tabMode == PasswordTabMode.ACTIVE_VAULT) {
                            OutlinedButton(
                                onClick = { confirmDialogAction = "MOVE_TO_TRASH" },
                                border = BorderStroke(1.dp, SoftDivider),
                                modifier = Modifier
                                    .pressPop3D(shape = RoundedCornerShape(14.dp))
                                    .testTag("bulk_trash_button")
                            ) {
                                Icon(imageVector = Icons.Outlined.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Remove (${selectedIds.size})")
                            }

                            Button(
                                onClick = {
                                    val currentState = uiState as? PasswordVaultUiState.Success
                                    currentState?.let { state ->
                                        val selectedList = state.items.filter { selectedIds.contains(it.metadata.id) }
                                        val doExport = { viewModel.exportSelected(selectedList) }
                                        if (requirePinSensitive) {
                                            pendingExportAction = doExport
                                        } else {
                                            doExport()
                                        }
                                    }
                                },
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                modifier = Modifier
                                    .pressPop3D(shape = RoundedCornerShape(14.dp))
                                    .testTag("bulk_export_button")
                            ) {
                                Icon(imageVector = Icons.Outlined.IosShare, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Export")
                            }
                        } else {
                            Button(
                                onClick = { confirmDialogAction = "RESTORE" },
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                modifier = Modifier
                                    .pressPop3D(shape = RoundedCornerShape(14.dp))
                                    .testTag("bulk_restore_button")
                            ) {
                                Icon(imageVector = Icons.Outlined.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Restore (${selectedIds.size})")
                            }

                            Button(
                                onClick = { confirmDialogAction = "PERMANENT_DELETE" },
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                modifier = Modifier
                                    .pressPop3D(shape = RoundedCornerShape(14.dp))
                                    .testTag("bulk_delete_button")
                            ) {
                                Icon(imageVector = Icons.Default.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Delete")
                            }
                        }
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Tab Header
            TabRow(
                selectedTabIndex = tabMode.ordinal,
                modifier = Modifier.fillMaxWidth()
            ) {
                PasswordTabMode.values().forEach { mode ->
                    Tab(
                        selected = tabMode == mode,
                        onClick = { viewModel.setTabMode(mode) },
                        text = {
                            Text(
                                text = mode.label,
                                fontWeight = if (tabMode == mode) FontWeight.Bold else FontWeight.Normal
                            )
                        },
                        modifier = Modifier.testTag("password_tab_${mode.name}")
                    )
                }
            }

            // Filter Chips Horizontal Scroll
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    FilterChip(
                        selected = selectedCategory == null,
                        onClick = { viewModel.setCategoryFilter(null) },
                        label = { Text("All Categories") },
                        elevation = FilterChipDefaults.filterChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier.pressPop3D(shape = RoundedCornerShape(8.dp))
                    )
                }
                items(PasswordCategory.DEFAULTS) { cat ->
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { viewModel.setCategoryFilter(if (selectedCategory == cat) null else cat) },
                        label = { Text(cat) },
                        elevation = FilterChipDefaults.filterChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier.pressPop3D(shape = RoundedCornerShape(8.dp))
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val filters = listOf(
                    PasswordFilterOption.ALL,
                    PasswordFilterOption.FAVORITES,
                    PasswordFilterOption.WEAK_PASSWORDS,
                    PasswordFilterOption.REUSED_PASSWORDS,
                    PasswordFilterOption.EXPIRED_PASSWORDS
                )

                filters.forEach { filter ->
                    FilterChip(
                        selected = selectedFilter == filter,
                        onClick = { viewModel.setFilterOption(filter) },
                        label = { Text(filter.label) },
                        elevation = FilterChipDefaults.filterChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier
                            .pressPop3D(shape = RoundedCornerShape(8.dp))
                            .testTag("filter_chip_${filter.name}")
                    )
                }
            }

            when (val state = uiState) {
                is PasswordVaultUiState.Loading -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                is PasswordVaultUiState.Error -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(text = state.message, color = MaterialTheme.colorScheme.error)
                    }
                }
                is PasswordVaultUiState.Success -> {
                    if (state.items.isEmpty()) {
                        EmptyStateView(tabMode = tabMode)
                    } else {
                        Column(modifier = Modifier.fillMaxSize()) {
                            // Weak / Reused Alert Banner
                            if (tabMode == PasswordTabMode.ACTIVE_VAULT && (state.healthReport.weakCount > 0 || state.healthReport.reusedPasswordsCount > 0)) {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 6.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Warning,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Text(
                                            text = "Health Alert: ${state.healthReport.weakCount} weak & ${state.healthReport.reusedPasswordsCount} reused password(s) detected.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                }
                            }

                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                items(
                                    items = state.items,
                                    key = { it.metadata.id }
                                ) { passwordItem ->
                                    val isSelected = selectedIds.contains(passwordItem.metadata.id)
                                    val isReused = passwordItem.passwordFingerprint.isNotBlank() &&
                                            state.items.count { it.passwordFingerprint == passwordItem.passwordFingerprint } > 1

                                    PasswordCard(
                                        item = passwordItem,
                                        isSelected = isSelected,
                                        isSelectionMode = isSelectionMode,
                                        isReused = isReused,
                                        onClick = {
                                            if (isSelectionMode) {
                                                viewModel.toggleSelection(passwordItem.metadata.id)
                                            } else {
                                                viewModel.openDetailModal(passwordItem)
                                            }
                                        },
                                        onLongClick = {
                                            viewModel.toggleSelection(passwordItem.metadata.id)
                                        },
                                        onFavoriteClick = {
                                            viewModel.toggleFavorite(passwordItem)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Health Dashboard Modal Sheet
    if (showHealthDashboard) {
        val currentState = uiState as? PasswordVaultUiState.Success
        if (currentState != null) {
            PasswordHealthDashboardSheet(
                report = currentState.healthReport,
                onDismiss = { showHealthDashboard = false }
            )
        }
    }

    // Detail Modal Dialog
    selectedDetailItem?.let { detailItem ->
        val currentState = uiState as? PasswordVaultUiState.Success
        val isReused = detailItem.passwordFingerprint.isNotBlank() &&
                (currentState?.items?.count { it.passwordFingerprint == detailItem.passwordFingerprint } ?: 0) > 1

        PasswordDetailModal(
            item = detailItem,
            decryptedPassword = decryptedPassword,
            isRevealed = isPasswordRevealed,
            decryptedHistory = decryptedHistory,
            isReused = isReused,
            onRevealRequested = { viewModel.revealPassword() },
            onHideRequested = { viewModel.clearDecryptedPassword() },
            onLoadHistoryRequested = { viewModel.loadPasswordHistory(detailItem) },
            onCopyWithAutoClear = { label, textToCopy -> viewModel.copyWithAutoClear(context, label, textToCopy) },
            onEditRequested = {
                editingItem = detailItem
                showEditorDialog = true
            },
            onDeleteRequested = {
                viewModel.moveToTrash(listOf(detailItem))
            },
            onClose = { viewModel.closeDetailModal() }
        )
    }

    // Editor & Generator Dialog
    if (showEditorDialog) {
        PasswordEditorDialog(
            initialItem = editingItem,
            initialPlaintextPassword = decryptedPassword ?: "",
            onSave = { title, username, email, password, websiteUrl, recoveryEmail, notes, tags, strength, categoryName, collections, expiryIntervalDays, changeReason ->
                viewModel.savePassword(
                    existingItemId = editingItem?.metadata?.id,
                    title = title,
                    username = username,
                    email = email,
                    passwordText = password,
                    websiteUrl = websiteUrl,
                    recoveryEmail = recoveryEmail,
                    notes = notes,
                    tags = tags,
                    strengthLabel = strength,
                    categoryName = categoryName,
                    collections = collections,
                    expiryIntervalDays = expiryIntervalDays,
                    changeReason = changeReason
                )
                showEditorDialog = false
                editingItem = null
            },
            onDismiss = {
                showEditorDialog = false
                editingItem = null
            }
        )
    }

    // Confirmation Dialogs
    confirmDialogAction?.let { action ->
        val state = uiState as? PasswordVaultUiState.Success
        val selectedItems = state?.items?.filter { selectedIds.contains(it.metadata.id) } ?: emptyList()

        AlertDialog(
            onDismissRequest = { confirmDialogAction = null },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            title = {
                Text(
                    text = when (action) {
                        "MOVE_TO_TRASH" -> "Move Credentials to Recently deleted?"
                        "RESTORE" -> "Restore Credentials?"
                        "PERMANENT_DELETE" -> "Permanently Delete Credentials?"
                        else -> "Confirm Action"
                    }
                )
            },
            text = {
                Text(
                    text = when (action) {
                        "MOVE_TO_TRASH" -> "Are you sure you want to move ${selectedItems.size} item(s) to Recently deleted?"
                        "RESTORE" -> "Are you sure you want to restore ${selectedItems.size} item(s) back to your active Vault?"
                        "PERMANENT_DELETE" -> "This action is permanent and cannot be undone. Are you sure you want to purge ${selectedItems.size} item(s)?"
                        else -> "Proceed with selected operation?"
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        when (action) {
                            "MOVE_TO_TRASH" -> viewModel.moveToTrash(selectedItems)
                            "RESTORE" -> viewModel.restoreFromTrash(selectedItems)
                            "PERMANENT_DELETE" -> viewModel.permanentDelete(selectedItems)
                        }
                        confirmDialogAction = null
                    },
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp)),
                    colors = if (action == "PERMANENT_DELETE") ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error) else ButtonDefaults.buttonColors()
                ) {
                    Text("Confirm")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmDialogAction = null },
                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    if (pendingExportAction != null) {
        com.example.ui.vault.VerifyVaultPinDialog(
            title = "Verify Vault PIN",
            subtitle = "Enter your Vault PIN to confirm exporting credentials.",
            onDismiss = { pendingExportAction = null },
            onPinVerified = {
                val action = pendingExportAction
                pendingExportAction = null
                action?.invoke()
            }
        )
    }
}

@Composable
private fun EmptyStateView(tabMode: PasswordTabMode) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Box(
                modifier = Modifier
                    .size(80.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (tabMode == PasswordTabMode.ACTIVE_VAULT) Icons.Default.VpnKey else Icons.Default.Delete,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(40.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = if (tabMode == PasswordTabMode.ACTIVE_VAULT) "No Passwords Stored" else "Recently deleted is empty",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = if (tabMode == PasswordTabMode.ACTIVE_VAULT) {
                    "Your encrypted password vault is currently empty. Tap the '+' button below to add your first credential."
                } else {
                    "There are no items in Recently deleted."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}
