package com.example.ui.vault.video

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.example.ui.theme.pressPop3D
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.data.model.VaultItemPayload

/**
 * Material 3 Video Vault Screen.
 * Complete feature set:
 * 1. SAF video picker import integration with progress tracking & duplicate handling.
 * 2. Hardware-backed chunk-based decrypted player integration ([SecureVideoPlayer]).
 * 3. Metadata-only real-time search & horizontal filter chips (4K, HD, Duration, Favorites, Collections).
 * 4. Sorting dropdown options (Newest, Oldest, Duration, Resolution, Size).
 * 5. Grid/List responsive toggle views with custom thumbnails & duration/resolution badges.
 * 6. Multi-selection action bar for bulk pinning, bulk favoriting, bulk collection assignment, bulk trash/purge.
 * 7. Video statistics dashboard with resolution & storage breakdown.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoVaultScreen(
    viewModel: VideoVaultViewModel,
    onBackClicked: () -> Unit
) {
    val context = LocalContext.current

    val tabMode by viewModel.tabMode.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val sortOption by viewModel.sortOption.collectAsState()
    val filterOption by viewModel.filterOption.collectAsState()
    val selectedCollectionFilter by viewModel.selectedCollectionFilter.collectAsState()
    val availableCollections by viewModel.availableCollections.collectAsState()
    val videoStatistics by viewModel.videoStatistics.collectAsState()
    val isStatisticsVisible by viewModel.isStatisticsVisible.collectAsState()
    val selectedItemIds by viewModel.selectedItemIds.collectAsState()
    val isSelectionMode by viewModel.isSelectionMode.collectAsState()
    val isGridView by viewModel.isGridView.collectAsState()
    val activePlayingItem by viewModel.activePlayingItem.collectAsState()
    val importProgress by viewModel.importProgress.collectAsState()
    val filteredVideos by viewModel.filteredVideos.collectAsState()
    val activeVideos by viewModel.activeVideos.collectAsState()
    val trashedVideos by viewModel.trashedVideos.collectAsState()
    val confirmationDialog by viewModel.confirmationDialog.collectAsState()

    var isSearchActive by remember { mutableStateOf(false) }
    var isSortMenuExpanded by remember { mutableStateOf(false) }

    val settingsViewModel: com.example.ui.settings.SettingsViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
        factory = com.example.ui.settings.SettingsViewModel.Factory(context.applicationContext)
    )
    val gridSize by settingsViewModel.gridSize.collectAsState()
    val requirePinSensitive by settingsViewModel.requirePinForSensitive.collectAsState()
    var pendingExportVideo by remember { mutableStateOf<VaultItemPayload.Video?>(null) }

    BackHandler(enabled = (isSelectionMode || isSearchActive) && activePlayingItem == null) {
        if (isSelectionMode) {
            viewModel.clearSelection()
        } else if (isSearchActive) {
            viewModel.setSearchQuery("")
            isSearchActive = false
        }
    }

    // Dialog State
    var collectionDialogTarget by remember { mutableStateOf<VaultItemPayload.Video?>(null) }
    var isBulkCollectionDialogVisible by remember { mutableStateOf(false) }
    var labelDialogTarget by remember { mutableStateOf<VaultItemPayload.Video?>(null) }
    var isBulkLabelDialogVisible by remember { mutableStateOf(false) }

    // SAF Video Picker Launcher
    val safVideoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.importVideos(context, uris)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (isSearchActive) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { viewModel.setSearchQuery(it) },
                            placeholder = { Text("Search video metadata...") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("video_search_input"),
                            trailingIcon = {
                                IconButton(
                                    onClick = {
                                        viewModel.setSearchQuery("")
                                        isSearchActive = false
                                    },
                                    modifier = Modifier.pressPop3D(shape = CircleShape)
                                ) {
                                    Icon(imageVector = Icons.Default.Close, contentDescription = "Close Search")
                                }
                            }
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Movie,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (tabMode == VideoTabMode.SECURE_TRASH) "Recently deleted" else "Video Vault",
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onBackClicked,
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .testTag("video_vault_back_button")
                    ) {
                        Icon(imageVector = Icons.Default.ArrowBack, contentDescription = "Back to Vault Home")
                    }
                },
                actions = {
                    if (!isSearchActive) {
                        IconButton(
                            onClick = { isSearchActive = true },
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .testTag("video_search_button")
                        ) {
                            Icon(imageVector = Icons.Default.Search, contentDescription = "Search Videos")
                        }
                    }

                    IconButton(
                        onClick = { viewModel.showStatisticsDialog() },
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .testTag("video_stats_button")
                    ) {
                        Icon(imageVector = Icons.Default.Analytics, contentDescription = "Vault Statistics")
                    }

                    IconButton(
                        onClick = { viewModel.toggleGridView(!isGridView) },
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .testTag("video_layout_toggle")
                    ) {
                        Icon(
                            imageVector = if (isGridView) Icons.Default.ViewList else Icons.Default.GridView,
                            contentDescription = "Toggle Grid/List View"
                        )
                    }

                    Box {
                        IconButton(
                            onClick = { isSortMenuExpanded = true },
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .testTag("video_sort_button")
                        ) {
                            Icon(imageVector = Icons.Default.Sort, contentDescription = "Sort Options")
                        }
                        DropdownMenu(
                            expanded = isSortMenuExpanded,
                            onDismissRequest = { isSortMenuExpanded = false }
                        ) {
                            VideoSortOption.values().forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.displayName) },
                                    onClick = {
                                        viewModel.setSortOption(option)
                                        isSortMenuExpanded = false
                                    },
                                    leadingIcon = {
                                        if (sortOption == option) {
                                            Icon(imageVector = Icons.Default.Check, contentDescription = null)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            if (tabMode == VideoTabMode.ACTIVE_VAULT) {
                ExtendedFloatingActionButton(
                    onClick = { safVideoPicker.launch(arrayOf("video/*")) },
                    elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier
                        .pressPop3D(shape = RoundedCornerShape(16.dp))
                        .testTag("video_import_fab"),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    icon = { Icon(imageVector = Icons.Default.VideoCall, contentDescription = null) },
                    text = { Text("Import Videos") }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Tab Selector
            TabRow(
                selectedTabIndex = if (tabMode == VideoTabMode.SECURE_TRASH) 1 else 0,
                modifier = Modifier.fillMaxWidth()
            ) {
                Tab(
                    selected = tabMode == VideoTabMode.ACTIVE_VAULT,
                    onClick = { viewModel.setTabMode(VideoTabMode.ACTIVE_VAULT) },
                    text = { Text("Active Vault (${activeVideos.size})") },
                    icon = { Icon(imageVector = Icons.Default.Movie, contentDescription = null) },
                    modifier = Modifier.testTag("video_active_tab")
                )
                Tab(
                    selected = tabMode == VideoTabMode.SECURE_TRASH,
                    onClick = { viewModel.setTabMode(VideoTabMode.SECURE_TRASH) },
                    text = { Text("Recently deleted (${trashedVideos.size})") },
                    icon = { Icon(imageVector = Icons.Default.Delete, contentDescription = null) },
                    modifier = Modifier.testTag("video_trash_tab")
                )
            }

            // Multi-Selection Action Bar
            AnimatedVisibility(
                visible = isSelectionMode,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${selectedItemIds.size} selected",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (tabMode == VideoTabMode.ACTIVE_VAULT) {
                                IconButton(
                                    onClick = { viewModel.bulkPinSelected(true) },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("video_bulk_pin_button")
                                ) {
                                    Icon(imageVector = Icons.Default.PushPin, contentDescription = "Bulk Pin")
                                }
                                IconButton(
                                    onClick = { viewModel.bulkFavoriteSelected(true) },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("video_bulk_favorite_button")
                                ) {
                                    Icon(imageVector = Icons.Default.Favorite, contentDescription = "Bulk Favorite", tint = MaterialTheme.colorScheme.error)
                                }
                                IconButton(
                                    onClick = { isBulkCollectionDialogVisible = true },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("video_bulk_collection_button")
                                ) {
                                    Icon(imageVector = Icons.Default.FolderSpecial, contentDescription = "Bulk Collection")
                                }
                                IconButton(
                                    onClick = { isBulkLabelDialogVisible = true },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("video_bulk_label_button")
                                ) {
                                    Icon(imageVector = Icons.Default.Label, contentDescription = "Bulk Label")
                                }
                                IconButton(
                                    onClick = { viewModel.requestConfirmation(VideoConfirmationType.MOVE_TO_TRASH) },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("video_bulk_trash_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = "Move to Trash",
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            } else {
                                IconButton(
                                    onClick = { viewModel.requestConfirmation(VideoConfirmationType.RESTORE) },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("video_bulk_restore_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Restore,
                                        contentDescription = "Restore Selected",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                                IconButton(
                                    onClick = { viewModel.requestConfirmation(VideoConfirmationType.PERMANENT_DELETE) },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("video_bulk_purge_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.DeleteForever,
                                        contentDescription = "Delete Permanently",
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            }
                            IconButton(
                                onClick = { viewModel.clearSelection() },
                                modifier = Modifier.pressPop3D(shape = CircleShape)
                            ) {
                                Icon(imageVector = Icons.Default.Close, contentDescription = "Clear Selection")
                            }
                        }
                    }
                }
            }

            // Collection Filter Bar
            if (availableCollections.isNotEmpty() && tabMode == VideoTabMode.ACTIVE_VAULT) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = selectedCollectionFilter == null,
                        onClick = { viewModel.setCollectionFilter(null) },
                        label = { Text("All Collections") },
                        elevation = FilterChipDefaults.filterChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier.pressPop3D(shape = RoundedCornerShape(8.dp))
                    )
                    availableCollections.forEach { colName ->
                        FilterChip(
                            selected = selectedCollectionFilter.equals(colName, ignoreCase = true),
                            onClick = {
                                if (selectedCollectionFilter.equals(colName, ignoreCase = true)) {
                                    viewModel.setCollectionFilter(null)
                                } else {
                                    viewModel.setCollectionFilter(colName)
                                }
                            },
                            label = { Text(colName) },
                            elevation = FilterChipDefaults.filterChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                            modifier = Modifier.pressPop3D(shape = RoundedCornerShape(8.dp))
                        )
                    }
                }
            }

            // Horizontal Filter Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                VideoFilterOption.values().forEach { filter ->
                    FilterChip(
                        selected = filterOption == filter,
                        onClick = { viewModel.setFilterOption(filter) },
                        label = { Text(filter.displayName) },
                        elevation = FilterChipDefaults.filterChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier
                            .pressPop3D(shape = RoundedCornerShape(8.dp))
                            .testTag("video_filter_${filter.name.lowercase()}")
                    )
                }
            }

            // Video Content Layout
            if (filteredVideos.isEmpty()) {
                EmptyVideoVaultState(
                    isTrashTab = tabMode == VideoTabMode.SECURE_TRASH,
                    searchQuery = searchQuery,
                    onImportClicked = { safVideoPicker.launch(arrayOf("video/*")) }
                )
            } else {
                if (isGridView) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(com.example.ui.settings.SettingsViewModel.computeColumnCount(gridSize)),
                        contentPadding = PaddingValues(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(filteredVideos, key = { it.metadata.id }) { payload ->
                            VideoCard(
                                payload = payload,
                                thumbnailService = viewModel.thumbnailService,
                                isSelectionMode = isSelectionMode,
                                isSelected = selectedItemIds.contains(payload.metadata.id),
                                onCardClicked = { viewModel.openVideoPlayer(payload) },
                                onLongClicked = { viewModel.toggleSelection(payload.metadata.id) },
                                onFavoriteToggled = { viewModel.toggleFavorite(payload) },
                                onPinToggled = { viewModel.togglePin(payload) },
                                onChangeCollectionRequested = { collectionDialogTarget = payload },
                                onManageLabelsRequested = { labelDialogTarget = payload },
                                onSelectionToggled = { viewModel.toggleSelection(payload.metadata.id) }
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(filteredVideos, key = { it.metadata.id }) { payload ->
                            VideoCard(
                                payload = payload,
                                thumbnailService = viewModel.thumbnailService,
                                isSelectionMode = isSelectionMode,
                                isSelected = selectedItemIds.contains(payload.metadata.id),
                                onCardClicked = { viewModel.openVideoPlayer(payload) },
                                onLongClicked = { viewModel.toggleSelection(payload.metadata.id) },
                                onFavoriteToggled = { viewModel.toggleFavorite(payload) },
                                onPinToggled = { viewModel.togglePin(payload) },
                                onChangeCollectionRequested = { collectionDialogTarget = payload },
                                onManageLabelsRequested = { labelDialogTarget = payload },
                                onSelectionToggled = { viewModel.toggleSelection(payload.metadata.id) }
                            )
                        }
                    }
                }
            }
        }
    }

    // Statistics Dashboard Dialog
    if (isStatisticsVisible) {
        VideoStatisticsDialog(
            statistics = videoStatistics,
            onDismiss = { viewModel.hideStatisticsDialog() }
        )
    }

    // Collection Picker Dialog (Individual)
    collectionDialogTarget?.let { target ->
        VideoCollectionPickerDialog(
            currentCollection = target.metadata.notes ?: "Personal",
            availableCollections = availableCollections,
            onCollectionSelected = { newCol ->
                viewModel.updateVideoCollection(target, newCol)
                collectionDialogTarget = null
            },
            onDismiss = { collectionDialogTarget = null }
        )
    }

    // Bulk Collection Dialog
    if (isBulkCollectionDialogVisible) {
        VideoCollectionPickerDialog(
            currentCollection = "Personal",
            availableCollections = availableCollections,
            onCollectionSelected = { newCol ->
                viewModel.bulkSetCollectionSelected(newCol)
                isBulkCollectionDialogVisible = false
            },
            onDismiss = { isBulkCollectionDialogVisible = false }
        )
    }

    // Label Manager Dialog (Individual)
    labelDialogTarget?.let { target ->
        VideoLabelManagementDialog(
            currentTags = target.metadata.tags,
            onAddLabel = { label -> viewModel.addVideoLabel(target, label) },
            onRemoveLabel = { labelId -> viewModel.removeVideoLabel(target, labelId) },
            onDismiss = { labelDialogTarget = null }
        )
    }

    // Bulk Label Dialog
    if (isBulkLabelDialogVisible) {
        VideoLabelManagementDialog(
            currentTags = emptyList(),
            onAddLabel = { label ->
                viewModel.bulkAddLabelSelected(label)
                isBulkLabelDialogVisible = false
            },
            onRemoveLabel = {},
            onDismiss = { isBulkLabelDialogVisible = false }
        )
    }

    // Confirmation Dialogs
    confirmationDialog?.let { dialogType ->
        val selectedItems = filteredVideos.filter { selectedItemIds.contains(it.metadata.id) }
        AlertDialog(
            onDismissRequest = { viewModel.dismissConfirmationDialog() },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            title = {
                Text(
                    when (dialogType) {
                        VideoConfirmationType.MOVE_TO_TRASH -> "Move to Recently deleted?"
                        VideoConfirmationType.PERMANENT_DELETE -> "Delete Permanently?"
                        VideoConfirmationType.RESTORE -> "Restore Videos?"
                    }
                )
            },
            text = {
                Text(
                    when (dialogType) {
                        VideoConfirmationType.MOVE_TO_TRASH -> "Selected ${selectedItems.size} video(s) will be moved to Recently deleted for 30 days. You can restore them anytime before expiry."
                        VideoConfirmationType.PERMANENT_DELETE -> "Selected ${selectedItems.size} video(s) will be permanently purged from encrypted storage. This action CANNOT be undone."
                        VideoConfirmationType.RESTORE -> "Restore ${selectedItems.size} video(s) back to the Active Video Vault?"
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        when (dialogType) {
                            VideoConfirmationType.MOVE_TO_TRASH -> viewModel.confirmMoveToTrash(selectedItems)
                            VideoConfirmationType.PERMANENT_DELETE -> viewModel.confirmPermanentDelete(selectedItems)
                            VideoConfirmationType.RESTORE -> viewModel.confirmRestore(selectedItems)
                        }
                    },
                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                ) {
                    Text(
                        when (dialogType) {
                            VideoConfirmationType.MOVE_TO_TRASH -> "Move"
                            VideoConfirmationType.PERMANENT_DELETE -> "Delete Forever"
                            VideoConfirmationType.RESTORE -> "Restore"
                        },
                        color = if (dialogType == VideoConfirmationType.PERMANENT_DELETE) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { viewModel.dismissConfirmationDialog() },
                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    // Import Progress Dialog
    importProgress?.let { progress ->
        AlertDialog(
            onDismissRequest = { if (progress.isFinished) viewModel.dismissImportProgress() },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            title = { Text(if (progress.isFinished) "Import Completed" else "Encrypting Videos...") },
            text = {
                Column {
                    if (!progress.isFinished) {
                        LinearProgressIndicator(
                            progress = {
                                if (progress.totalCount > 0) progress.processedCount.toFloat() / progress.totalCount else 0f
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Importing file ${progress.processedCount + 1} of ${progress.totalCount}: ${progress.currentFileName}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text("Successfully imported: ${progress.importedItems.size}")
                        if (progress.duplicatesCount > 0) {
                            Text("Duplicates skipped: ${progress.duplicatesCount}")
                        }
                        if (progress.failedItems.isNotEmpty()) {
                            Text(
                                "Quarantined / Failed: ${progress.failedItems.size}",
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (progress.isFinished) {
                    TextButton(
                        onClick = { viewModel.dismissImportProgress() },
                        modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                    ) {
                        Text("Done")
                    }
                }
            }
        )
    }

    // Secure Decrypted Video Player Overlay
    activePlayingItem?.let { payload ->
        SecureVideoPlayer(
            payload = payload,
            storageService = viewModel.storageService,
            encryptionService = viewModel.encryptionService,
            auditLogService = viewModel.auditLogService,
            sessionManager = viewModel.sessionManager,
            onClose = { viewModel.closeVideoPlayer() },
            onExportRequested = {
                if (requirePinSensitive) {
                    pendingExportVideo = payload
                } else {
                    viewModel.exportVideo(context, payload)
                }
            },
            onRegisterPlayerCleanup = { cleanup -> viewModel.registerActivePlayerCleanup(cleanup) }
        )
    }

    if (pendingExportVideo != null) {
        com.example.ui.vault.VerifyVaultPinDialog(
            title = "Verify Vault PIN",
            subtitle = "Enter your Vault PIN to confirm exporting video.",
            onDismiss = { pendingExportVideo = null },
            onPinVerified = {
                val toExport = pendingExportVideo
                pendingExportVideo = null
                if (toExport != null) {
                    viewModel.exportVideo(context, toExport)
                }
            }
        )
    }
}

@Composable
private fun EmptyVideoVaultState(
    isTrashTab: Boolean,
    searchQuery: String,
    onImportClicked: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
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
                    imageVector = if (isTrashTab) Icons.Default.DeleteOutline else Icons.Default.Movie,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(40.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = if (searchQuery.isNotBlank()) "No Matching Videos Found" else if (isTrashTab) "Recently deleted is empty" else "No Videos Stored",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = if (searchQuery.isNotBlank()) "Try broadening your search query or filter." else if (isTrashTab) "Deleted videos stay in Recently deleted for 30 days before permanent purge." else "Import MP4, MKV, MOV, AVI, or WEBM videos to protect them with hardware-backed AES-256 encryption.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            if (!isTrashTab && searchQuery.isBlank()) {
                Spacer(modifier = Modifier.height(20.dp))
                Button(
                    onClick = onImportClicked,
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier
                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                        .testTag("video_empty_import_button")
                ) {
                    Icon(imageVector = Icons.Default.VideoCall, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Select Video File")
                }
            }
        }
    }
}
