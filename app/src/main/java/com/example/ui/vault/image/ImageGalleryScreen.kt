package com.example.ui.vault.image

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import com.example.data.model.VaultItemPayload
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.RestoreFromTrash
import androidx.compose.material.icons.outlined.Sort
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageGalleryScreen(
    viewModel: ImageGalleryViewModel,
    onBackClicked: () -> Unit
) {
    val context = LocalContext.current

    val galleryState by viewModel.galleryState.collectAsStateWithLifecycle()
    val tabMode by viewModel.tabMode.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val sortOption by viewModel.sortOption.collectAsStateWithLifecycle()
    val filterOption by viewModel.filterOption.collectAsStateWithLifecycle()
    val isSelectionMode by viewModel.isSelectionMode.collectAsStateWithLifecycle()
    val selectedItemIds by viewModel.selectedItemIds.collectAsStateWithLifecycle()
    val confirmationDialog by viewModel.confirmationDialog.collectAsStateWithLifecycle()
    val bulkProgress by viewModel.bulkProgress.collectAsStateWithLifecycle()

    val activeViewerItem by viewModel.activeViewerItem.collectAsStateWithLifecycle()
    val viewerDecryptedBitmap by viewModel.viewerDecryptedBitmap.collectAsStateWithLifecycle()
    val viewerLoading by viewModel.viewerLoading.collectAsStateWithLifecycle()
    val viewerError by viewModel.viewerError.collectAsStateWithLifecycle()
    val thumbnailBitmaps by viewModel.thumbnailBitmaps.collectAsStateWithLifecycle()
    val integrityCheckState by viewModel.integrityCheckState.collectAsStateWithLifecycle()

    var isSearchActive by remember { mutableStateOf(false) }
    var isSortMenuExpanded by remember { mutableStateOf(false) }

    val settingsViewModel: com.example.ui.settings.SettingsViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
        factory = com.example.ui.settings.SettingsViewModel.Factory(context.applicationContext)
    )
    val gridSize by settingsViewModel.gridSize.collectAsStateWithLifecycle()
    val requirePinSensitive by settingsViewModel.requirePinForSensitive.collectAsStateWithLifecycle()
    var pendingExportItems by remember { mutableStateOf<List<VaultItemPayload.Image>?>(null) }

    BackHandler(
        enabled = (isSelectionMode || isSearchActive) &&
            activeViewerItem == null &&
            confirmationDialog == null
    ) {
        if (isSelectionMode) {
            viewModel.clearSelection()
        } else if (isSearchActive) {
            isSearchActive = false
            viewModel.updateSearchQuery("")
        }
    }

    // Multi-photo picker launcher
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(50)
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.importImageUris(uris)
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }

    Scaffold(
        topBar = {
            if (isSelectionMode) {
                // Contextual Selection Bar
                TopAppBar(
                    title = {
                        Text(
                            text = "${selectedItemIds.size} Selected",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = { viewModel.clearSelection() },
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .testTag("selection_clear_button")
                        ) {
                            Icon(imageVector = Icons.Default.Close, contentDescription = "Clear Selection")
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = { viewModel.selectAll() },
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .testTag("selection_select_all_button")
                        ) {
                            Icon(imageVector = Icons.Default.SelectAll, contentDescription = "Select All")
                        }

                        if (tabMode == GalleryTabMode.ACTIVE_VAULT) {
                            IconButton(
                                onClick = {
                                    val currentItems = (galleryState as? ImageGalleryState.Success)?.items ?: emptyList()
                                    val selected = currentItems.filter { selectedItemIds.contains(it.metadata.id) }
                                    val allFav = selected.all { it.metadata.isFavorite }
                                    selected.forEach { viewModel.toggleFavorite(it) }
                                },
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("selection_favorite_button")
                            ) {
                                Icon(imageVector = Icons.Outlined.Favorite, contentDescription = "Favorite Selected")
                            }

                            IconButton(
                                onClick = {
                                    val currentItems = (galleryState as? ImageGalleryState.Success)?.items ?: emptyList()
                                    val selected = currentItems.filter { selectedItemIds.contains(it.metadata.id) }
                                    if (requirePinSensitive) {
                                        pendingExportItems = selected
                                    } else {
                                        viewModel.exportItems(context, selected)
                                    }
                                },
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("selection_export_button")
                            ) {
                                Icon(imageVector = Icons.Default.IosShare, contentDescription = "Export Selected")
                            }

                            IconButton(
                                onClick = {
                                    val currentItems = (galleryState as? ImageGalleryState.Success)?.items ?: emptyList()
                                    val selected = currentItems.filter { selectedItemIds.contains(it.metadata.id) }
                                    viewModel.requestMoveToTrash(selected)
                                },
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("selection_trash_button")
                            ) {
                                Icon(imageVector = Icons.Default.Delete, contentDescription = "Move Selected to Recently deleted", tint = MaterialTheme.colorScheme.error)
                            }
                        } else {
                            // Secure Trash Mode Contextual Actions
                            IconButton(
                                onClick = {
                                    val currentItems = (galleryState as? ImageGalleryState.Success)?.items ?: emptyList()
                                    val selected = currentItems.filter { selectedItemIds.contains(it.metadata.id) }
                                    viewModel.requestRestore(selected)
                                },
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("selection_restore_button")
                            ) {
                                Icon(imageVector = Icons.Outlined.RestoreFromTrash, contentDescription = "Restore Selected")
                            }

                            IconButton(
                                onClick = {
                                    val currentItems = (galleryState as? ImageGalleryState.Success)?.items ?: emptyList()
                                    val selected = currentItems.filter { selectedItemIds.contains(it.metadata.id) }
                                    viewModel.requestPermanentDelete(selected)
                                },
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("selection_delete_forever_button")
                            ) {
                                Icon(imageVector = Icons.Outlined.DeleteForever, contentDescription = "Delete Permanently", tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                )
            } else {
                // Standard Top AppBar
                Column {
                    TopAppBar(
                        title = {
                            if (isSearchActive) {
                                OutlinedTextField(
                                    value = searchQuery,
                                    onValueChange = { viewModel.updateSearchQuery(it) },
                                    placeholder = { Text("Search by name, tags, notes...") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(end = 8.dp)
                                        .testTag("gallery_search_input"),
                                    trailingIcon = {
                                        if (searchQuery.isNotEmpty()) {
                                            IconButton(
                                                onClick = { viewModel.updateSearchQuery("") },
                                                modifier = Modifier.pressPop3D(shape = CircleShape)
                                            ) {
                                                Icon(imageVector = Icons.Default.Clear, contentDescription = "Clear Search")
                                            }
                                        }
                                    }
                                )
                            } else {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Default.Image,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(24.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = if (tabMode == GalleryTabMode.ACTIVE_VAULT) "Image Vault" else "Recently deleted",
                                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                                    )
                                }
                            }
                        },
                        navigationIcon = {
                            IconButton(
                                onClick = {
                                    if (isSearchActive) {
                                        isSearchActive = false
                                        viewModel.updateSearchQuery("")
                                    } else {
                                        onBackClicked()
                                    }
                                },
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("gallery_back_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ArrowBack,
                                    contentDescription = "Back"
                                )
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = { isSearchActive = !isSearchActive },
                                modifier = Modifier
                                    .pressPop3D(shape = CircleShape)
                                    .testTag("gallery_search_toggle")
                            ) {
                                Icon(
                                    imageVector = if (isSearchActive) Icons.Default.Close else Icons.Default.Search,
                                    contentDescription = "Search"
                                )
                            }

                            Box {
                                IconButton(
                                    onClick = { isSortMenuExpanded = true },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("gallery_sort_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Sort,
                                        contentDescription = "Sort Images"
                                    )
                                }

                                DropdownMenu(
                                    expanded = isSortMenuExpanded,
                                    onDismissRequest = { isSortMenuExpanded = false }
                                ) {
                                    SortOption.values().forEach { option ->
                                        DropdownMenuItem(
                                            text = { Text(option.label) },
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

                            if (tabMode == GalleryTabMode.ACTIVE_VAULT) {
                                IconButton(
                                    onClick = {
                                        photoPickerLauncher.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    },
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("gallery_import_action")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.AddPhotoAlternate,
                                        contentDescription = "Import Images",
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    )

                    // Tab Selector Row: Vault vs Secure Trash
                    SecondaryTabRow(
                        selectedTabIndex = tabMode.ordinal,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Tab(
                            selected = tabMode == GalleryTabMode.ACTIVE_VAULT,
                            onClick = { viewModel.setTabMode(GalleryTabMode.ACTIVE_VAULT) },
                            text = { Text("Vault Gallery") },
                            icon = { Icon(imageVector = Icons.Default.PhotoLibrary, contentDescription = null) },
                            modifier = Modifier.testTag("tab_vault_gallery")
                        )
                        Tab(
                            selected = tabMode == GalleryTabMode.SECURE_TRASH,
                            onClick = { viewModel.setTabMode(GalleryTabMode.SECURE_TRASH) },
                            text = { Text("Recently deleted") },
                            icon = { Icon(imageVector = Icons.Default.DeleteSweep, contentDescription = null) },
                            modifier = Modifier.testTag("tab_secure_trash")
                        )
                    }

                    // Filter Chips Bar
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterOption.values().forEach { option ->
                            FilterChip(
                                selected = filterOption == option,
                                onClick = { viewModel.setFilterOption(option) },
                                label = { Text(option.label) },
                                leadingIcon = if (filterOption == option) {
                                    { Icon(imageVector = Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else null,
                                elevation = FilterChipDefaults.filterChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                                modifier = Modifier
                                    .pressPop3D(shape = RoundedCornerShape(8.dp))
                                    .testTag("filter_chip_${option.name}")
                            )
                        }
                    }
                }
            }
        },
        floatingActionButton = {
            if (!isSelectionMode && tabMode == GalleryTabMode.ACTIVE_VAULT) {
                FloatingActionButton(
                    onClick = {
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    shape = CircleShape,
                    elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    modifier = Modifier
                        .pressPop3D(shape = CircleShape)
                        .testTag("gallery_add_fab"),
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = "Import Images"
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Bulk Progress Indicator Bar
                bulkProgress?.let { (progressText, fraction) ->
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = progressText,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }

                when (val state = galleryState) {
                    is ImageGalleryState.Loading -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.testTag("gallery_loading_indicator")
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    text = "Accessing encrypted storage...",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    is ImageGalleryState.Empty -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(96.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (tabMode == GalleryTabMode.SECURE_TRASH) Icons.Default.DeleteSweep else Icons.Default.PhotoLibrary,
                                    contentDescription = "Empty",
                                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
                                    modifier = Modifier.size(48.dp)
                                )
                            }

                            Spacer(modifier = Modifier.height(20.dp))

                            Text(
                                text = when {
                                    searchQuery.isNotBlank() -> "No Search Results"
                                    filterOption != FilterOption.ALL -> "No ${filterOption.label} Images"
                                    tabMode == GalleryTabMode.SECURE_TRASH -> "Recently deleted is empty"
                                    else -> "No Encrypted Images Stored"
                                },
                                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onBackground
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            Text(
                                text = when {
                                    searchQuery.isNotBlank() -> "No images matched '$searchQuery'. Try adjusting your search query or filters."
                                    filterOption != FilterOption.ALL -> "No images match the '${filterOption.label}' metadata filter."
                                    tabMode == GalleryTabMode.SECURE_TRASH -> "Items moved to Recently deleted remain encrypted here for 30 days until restored or deleted permanently."
                                    else -> "Import photos to protect them with hardware-backed AES-256 encryption."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )

                            if (tabMode == GalleryTabMode.ACTIVE_VAULT && searchQuery.isBlank() && filterOption == FilterOption.ALL) {
                                Spacer(modifier = Modifier.height(24.dp))
                                Button(
                                    onClick = {
                                        photoPickerLauncher.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                    modifier = Modifier
                                        .pressPop3D(shape = RoundedCornerShape(12.dp))
                                        .testTag("empty_import_button")
                                ) {
                                    Icon(imageVector = Icons.Default.Upload, contentDescription = null)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Import Images Now")
                                }
                            }
                        }
                    }

                    is ImageGalleryState.Error -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Error,
                                contentDescription = "Error",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(48.dp)
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = state.message,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    is ImageGalleryState.Success -> {
                        Column(modifier = Modifier.fillMaxSize()) {
                            // Import Progress Banner
                            state.importProgress?.let { progress ->
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(20.dp),
                                            strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "Importing ${progress.processedCount}/${progress.totalCount} images...",
                                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                                color = MaterialTheme.colorScheme.onPrimaryContainer
                                            )
                                            Text(
                                                text = progress.currentFileName,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }

                            // Header Summary Strip
                            val totalBytes = remember(state.items) { state.items.sumOf { it.metadata.sizeBytes } }
                            val formattedTotalSize = remember(totalBytes) {
                                val mb = totalBytes / (1024.0 * 1024.0)
                                String.format(Locale.US, "%.1f MB", mb)
                            }

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${state.filteredCount} Image${if (state.filteredCount != 1) "s" else ""}",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant
                                ) {
                                    Text(
                                        text = formattedTotalSize,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            // Grid View
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(com.example.ui.settings.SettingsViewModel.computeColumnCount(gridSize)),
                                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(
                                    items = state.items,
                                    key = { it.metadata.id }
                                ) { item ->
                                    val isSelected = selectedItemIds.contains(item.metadata.id)
                                    ImageCard(
                                        item = item,
                                        thumbnailBitmap = thumbnailBitmaps[item.metadata.id],
                                        isSelected = isSelected,
                                        isSelectionMode = isSelectionMode,
                                        onClick = {
                                            if (isSelectionMode) {
                                                viewModel.toggleItemSelection(item.metadata.id)
                                            } else {
                                                viewModel.openImageViewer(item)
                                            }
                                        },
                                        onLongClick = {
                                            if (!isSelectionMode) {
                                                viewModel.toggleSelectionMode()
                                            }
                                            viewModel.toggleItemSelection(item.metadata.id)
                                        },
                                        onFavoriteClick = {
                                            viewModel.toggleFavorite(item)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Secure Image Viewer Modal
            activeViewerItem?.let { viewerItem ->
                SecureImageViewer(
                    item = viewerItem,
                    decryptedBitmap = viewerDecryptedBitmap,
                    isLoading = viewerLoading,
                    errorMessage = viewerError,
                    integrityCheckState = integrityCheckState,
                    onVerifyIntegrity = { id -> viewModel.verifyImageIntegrity(id) },
                    onClose = { viewModel.closeImageViewer() },
                    onNavigateNext = { viewModel.navigateNext() },
                    onNavigatePrevious = { viewModel.navigatePrevious() }
                )
            }

            // Confirmation Dialogs
            confirmationDialog?.let { dialog ->
                when (dialog) {
                    is ConfirmationDialogType.MoveToTrash -> {
                        AlertDialog(
                            onDismissRequest = { viewModel.dismissConfirmationDialog() },
                            containerColor = MaterialTheme.colorScheme.background,
                            tonalElevation = 0.dp,
                            title = {
                                Text(
                                    text = if (dialog.items.size == 1) "Move to Recently deleted?" else "Move ${dialog.items.size} Images to Recently deleted?"
                                )
                            },
                            text = {
                                Text("This image will remain encrypted for 30 days and can be restored anytime before expiry.")
                            },
                            confirmButton = {
                                Button(
                                    onClick = { viewModel.confirmMoveToTrash(dialog.items) },
                                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                    modifier = Modifier
                                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                                        .testTag("dialog_confirm_trash_button")
                                ) {
                                    Text("Move")
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = { viewModel.dismissConfirmationDialog() },
                                    modifier = Modifier
                                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                                        .testTag("dialog_cancel_trash_button")
                                ) {
                                    Text("Cancel")
                                }
                            }
                        )
                    }

                    is ConfirmationDialogType.PermanentDelete -> {
                        AlertDialog(
                            onDismissRequest = { viewModel.dismissConfirmationDialog() },
                            containerColor = MaterialTheme.colorScheme.background,
                            tonalElevation = 0.dp,
                            title = {
                                Text(
                                    text = if (dialog.items.size == 1) "Permanently Delete?" else "Permanently Delete ${dialog.items.size} Images?"
                                )
                            },
                            text = {
                                Text("This action cannot be undone. Encrypted payload and metadata will be permanently destroyed.")
                            },
                            confirmButton = {
                                Button(
                                    onClick = { viewModel.confirmPermanentDelete(dialog.items) },
                                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                    modifier = Modifier
                                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                                        .testTag("dialog_confirm_delete_button")
                                ) {
                                    Text("Delete")
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = { viewModel.dismissConfirmationDialog() },
                                    modifier = Modifier
                                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                                        .testTag("dialog_cancel_delete_button")
                                ) {
                                    Text("Cancel")
                                }
                            }
                        )
                    }

                    is ConfirmationDialogType.Restore -> {
                        AlertDialog(
                            onDismissRequest = { viewModel.dismissConfirmationDialog() },
                            containerColor = MaterialTheme.colorScheme.background,
                            tonalElevation = 0.dp,
                            title = {
                                Text(
                                    text = if (dialog.items.size == 1) "Restore Image?" else "Restore ${dialog.items.size} Images?"
                                )
                            },
                            text = {
                                Text("This image will be moved back into your active Encrypted Vault.")
                            },
                            confirmButton = {
                                Button(
                                    onClick = { viewModel.confirmRestore(dialog.items) },
                                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                    modifier = Modifier
                                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                                        .testTag("dialog_confirm_restore_button")
                                ) {
                                    Text("Restore")
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = { viewModel.dismissConfirmationDialog() },
                                    modifier = Modifier
                                        .pressPop3D(shape = RoundedCornerShape(14.dp))
                                        .testTag("dialog_cancel_restore_button")
                                ) {
                                    Text("Cancel")
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    if (pendingExportItems != null) {
        com.example.ui.vault.VerifyVaultPinDialog(
            title = "Verify Vault PIN",
            subtitle = "Enter your Vault PIN to confirm exporting images.",
            onDismiss = { pendingExportItems = null },
            onPinVerified = {
                val toExport = pendingExportItems ?: emptyList()
                pendingExportItems = null
                viewModel.exportItems(context, toExport)
            }
        )
    }
}
