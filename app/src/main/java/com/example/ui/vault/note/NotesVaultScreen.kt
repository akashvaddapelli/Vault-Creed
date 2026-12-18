package com.example.ui.vault.note

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.BorderStroke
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
import com.example.data.model.BaseVaultItem
import com.example.data.vault.note.ReadingTimeCalculator
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesVaultScreen(
    viewModel: NotesVaultViewModel,
    onBackClicked: () -> Unit,
    startWithNewNote: Boolean = false,
    onConsumedStartWithNewNote: () -> Unit = {}
) {
    val notes by viewModel.notes.collectAsState()
    val noteWordCounts by viewModel.noteWordCounts.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val sortOption by viewModel.sortOption.collectAsState()
    val filterOption by viewModel.filterOption.collectAsState()
    val isTrashMode by viewModel.isTrashMode.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val statistics by viewModel.statistics.collectAsState()

    val selectedNoteId by viewModel.selectedNoteId.collectAsState()
    val activeNoteContent by viewModel.activeNoteContent.collectAsState()

    LaunchedEffect(startWithNewNote) {
        if (startWithNewNote) {
            viewModel.startNewNote()
            onConsumedStartWithNewNote()
        }
    }

    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var showStatsDialog by remember { mutableStateOf(false) }
    var noteToDelete by remember { mutableStateOf<BaseVaultItem?>(null) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    // File picker for importing plain text / markdown files
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { viewModel.importNoteFile(it) }
    }

    if (selectedNoteId != null || activeNoteContent != null) {
        // Render markdown editor
        val noteItem = notes.firstOrNull { it.id == selectedNoteId }
        SecureNoteEditor(
            noteTitle = noteItem?.title ?: "",
            contentPayload = activeNoteContent,
            isFavoriteInitial = noteItem?.isFavorite ?: false,
            isPinnedInitial = noteItem?.isPinned ?: false,
            onSave = { title, content, color, reminder, isFav, isPin, summary ->
                viewModel.saveNote(
                    title = title,
                    markdownContent = content,
                    colorAccent = color,
                    reminderPlaceholder = reminder,
                    isFavorite = isFav,
                    isPinned = isPin,
                    tags = noteItem?.tags ?: emptyList(),
                    modificationSummary = summary
                )
            },
            onRestoreVersion = { version ->
                viewModel.restoreVersion(version)
            },
            onBack = {
                viewModel.selectNote(null)
            }
        )
        return
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        if (isTrashMode) "Recently deleted" else "Secure Notes Vault",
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
                        Icon(Icons.Default.QueryStats, contentDescription = "Note Statistics")
                    }
                    IconButton(
                        onClick = { viewModel.setTrashMode(!isTrashMode) },
                        modifier = Modifier.pressPop3D(shape = CircleShape)
                    ) {
                        Icon(
                            imageVector = if (isTrashMode) Icons.Default.Inventory else Icons.Default.Delete,
                            contentDescription = if (isTrashMode) "Active Notes" else "Recently deleted",
                            tint = if (isTrashMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            )
        },
        floatingActionButton = {
            if (!isTrashMode) {
                Column(horizontalAlignment = Alignment.End) {
                    // Import file FAB
                    SmallFloatingActionButton(
                        onClick = { filePicker.launch("text/*") },
                        shape = CircleShape,
                        elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .padding(bottom = 8.dp)
                    ) {
                        Icon(Icons.Default.UploadFile, contentDescription = "Import Markdown/TXT")
                    }

                    // Create new note FAB
                    FloatingActionButton(
                        onClick = { viewModel.startNewNote() },
                        shape = CircleShape,
                        elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                        containerColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .testTag("add_note_fab")
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "New Note")
                    }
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
            // Dashboard / Quick Info Banner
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
                    Column {
                        Text(
                            text = "Notes Session",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Drafts are stored fully encrypted using Keystore AES-256.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        Icons.Default.EnhancedEncryption,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            // Search and Controls
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { viewModel.setSearchQuery(it) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Search notes by title or tags...") },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp)
                    .testTag("notes_search_field"),
                shape = RoundedCornerShape(24.dp),
                singleLine = true
            )

            // Scrollable Filters
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Sorting Selector Dropdown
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
                        NoteSortOption.values().forEach { option ->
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

                // Filter Selector Dropdown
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
                        NoteFilterOption.values().forEach { option ->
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
            } else if (notes.isEmpty()) {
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
                            Icons.Default.NoteAlt,
                            contentDescription = null,
                            modifier = Modifier.size(64.dp),
                            tint = MaterialTheme.colorScheme.outline
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = if (isTrashMode) "Recently deleted is empty." else "No notes found.",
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
                    items(notes, key = { it.id }) { note ->
                        val words = noteWordCounts[note.id] ?: 0
                        NoteCard(
                            note = note,
                            colorAccentHex = "#3B82F6",
                            wordCount = words,
                            readingTime = ReadingTimeCalculator.formatReadingTime(words),
                            onClick = {
                                if (isTrashMode) {
                                    noteToDelete = note
                                    showDeleteDialog = true
                                } else {
                                    viewModel.selectNote(note.id)
                                }
                            },
                            onLongClick = {
                                noteToDelete = note
                                showDeleteDialog = true
                            },
                            onToggleFavorite = {
                                viewModel.toggleFavorite(note)
                            },
                            onTogglePin = {
                                viewModel.togglePin(note)
                            }
                        )
                    }
                }
            }
        }
    }

    // Statistcs Dialog
    if (showStatsDialog) {
        NoteStatisticsDialog(
            stats = statistics,
            onDismiss = { showStatsDialog = false }
        )
    }

    // Delete Confirmation Dialog
    if (showDeleteDialog && noteToDelete != null) {
        NoteDeleteConfirmationDialog(
            title = noteToDelete!!.title,
            isPermanent = isTrashMode,
            onConfirm = {
                val currentItem = noteToDelete
                if (currentItem != null) {
                    if (isTrashMode) {
                        viewModel.deleteNotePermanently(currentItem.id)
                    } else {
                        viewModel.moveNoteToTrash(currentItem.id)
                    }
                }
                noteToDelete = null
                showDeleteDialog = false
            },
            onDismiss = {
                noteToDelete = null
                showDeleteDialog = false
            }
        )
    }
}
