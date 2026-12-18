package com.example.ui.vault.note

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.SecureFlagPolicy
import com.example.data.vault.note.model.NoteContentPayload
import com.example.data.vault.note.model.NoteVersion
import com.example.security.EnforceSecureWindowFlag
import com.example.ui.theme.pressPop3D
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SecureNoteEditor(
    noteTitle: String,
    contentPayload: NoteContentPayload?,
    onSave: (
        title: String,
        content: String,
        colorAccent: String,
        reminder: String?,
        isFavorite: Boolean,
        isPinned: Boolean,
        summary: String
    ) -> Unit,
    onRestoreVersion: (NoteVersion) -> Unit,
    onBack: () -> Unit,
    isFavoriteInitial: Boolean = false,
    isPinnedInitial: Boolean = false
) {
    EnforceSecureWindowFlag("SecureNoteEditor")

    var title by remember { mutableStateOf(noteTitle) }
    var contentText by remember { mutableStateOf(TextFieldValue(contentPayload?.markdownContent ?: "")) }
    var colorAccent by remember { mutableStateOf(contentPayload?.colorAccent ?: "#3B82F6") }
    var reminderPlaceholder by remember { mutableStateOf(contentPayload?.reminderPlaceholder ?: "") }
    var isFavorite by remember { mutableStateOf(isFavoriteInitial) }
    var isPinned by remember { mutableStateOf(isPinnedInitial) }

    // Sync with payload updates
    LaunchedEffect(contentPayload) {
        if (contentPayload != null) {
            contentText = TextFieldValue(contentPayload.markdownContent)
            colorAccent = contentPayload.colorAccent
            reminderPlaceholder = contentPayload.reminderPlaceholder ?: ""
        }
    }

    // Undo / Redo History Stack
    val undoStack = remember { mutableStateListOf<String>() }
    val redoStack = remember { mutableStateListOf<String>() }
    var programmaticallyChanging by remember { mutableStateOf(false) }

    BackHandler {
        onBack()
    }

    DisposableEffect(Unit) {
        onDispose {
            title = ""
            contentText = TextFieldValue("")
            reminderPlaceholder = ""
            undoStack.clear()
            redoStack.clear()
        }
    }

    // Autosave timer
    var hasUnsavedChanges by remember { mutableStateOf(false) }
    LaunchedEffect(contentText.text, title) {
        if (contentText.text.isNotEmpty() || title.isNotEmpty()) {
            hasUnsavedChanges = true
        }
    }

    LaunchedEffect(hasUnsavedChanges) {
        while (true) {
            delay(15000) // Autosave every 15 seconds if dirty
            if (hasUnsavedChanges) {
                onSave(
                    title.ifBlank { "Untitled Note" },
                    contentText.text,
                    colorAccent,
                    reminderPlaceholder.takeIf { it.isNotEmpty() },
                    isFavorite,
                    isPinned,
                    "Autosave"
                )
                hasUnsavedChanges = false
            }
        }
    }

    // Capture Undo States (debounce to avoid stacking every character)
    LaunchedEffect(contentText.text) {
        if (programmaticallyChanging) {
            programmaticallyChanging = false
            return@LaunchedEffect
        }
        delay(300) // Wait for typing pause
        if (undoStack.isEmpty() || undoStack.last() != contentText.text) {
            if (undoStack.size > 50) undoStack.removeAt(0)
            undoStack.add(contentText.text)
            redoStack.clear()
        }
    }

    fun triggerUndo() {
        if (undoStack.size > 1) {
            programmaticallyChanging = true
            val currentState = undoStack.removeAt(undoStack.lastIndex)
            redoStack.add(currentState)
            val prevState = undoStack.last()
            contentText = TextFieldValue(prevState)
        }
    }

    fun triggerRedo() {
        if (redoStack.isNotEmpty()) {
            programmaticallyChanging = true
            val nextState = redoStack.removeAt(redoStack.lastIndex)
            undoStack.add(nextState)
            contentText = TextFieldValue(nextState)
        }
    }

    // Quick Insert Toolbar Actions
    fun insertFormatting(prefix: String, suffix: String = "") {
        val selStart = contentText.selection.start
        val selEnd = contentText.selection.end
        val rawText = contentText.text

        val before = rawText.substring(0, selStart)
        val selected = rawText.substring(selStart, selEnd)
        val after = rawText.substring(selEnd)

        val newText = "$before$prefix$selected$suffix$after"
        val newSelectionCursor = selStart + prefix.length + selected.length

        contentText = TextFieldValue(
            text = newText,
            selection = androidx.compose.ui.text.TextRange(newSelectionCursor)
        )
    }

    // Theme Mode
    var isDarkTheme by remember { mutableStateOf(true) } // Custom toggle for Dark / Premium White themes

    // Responsive split layout (tablet vs phone)
    val configuration = LocalConfiguration.current
    val isTabletLayout = configuration.screenWidthDp >= 600
    var showPreviewOnlyOnPhone by remember { mutableStateOf(false) }

    val accentColors = listOf("#3B82F6", "#EF4444", "#10B981", "#F59E0B", "#8B5CF6", "#EC4899", "#FFFFFF")

    MaterialTheme(
        colorScheme = if (isDarkTheme) darkColorScheme(
            background = Color(0xFF121212),
            surface = Color(0xFF1E1E1E),
            primary = Color(0xFF3B82F6),
            onBackground = Color(0xFFF3F4F6)
        ) else lightColorScheme(
            background = Color(0xFFF9FAFB), // Clean premium white canvas
            surface = Color(0xFFFFFFFF),
            primary = Color(0xFF2563EB),
            onBackground = Color(0xFF111827)
        )
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        OutlinedTextField(
                            value = title,
                            onValueChange = { title = it },
                            placeholder = { Text("Note Title") },
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent
                            ),
                            textStyle = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("note_title_input")
                        )
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = {
                                if (hasUnsavedChanges) {
                                    onSave(
                                        title.ifBlank { "Untitled Note" },
                                        contentText.text,
                                        colorAccent,
                                        reminderPlaceholder.takeIf { it.isNotEmpty() },
                                        isFavorite,
                                        isPinned,
                                        "Manual Save"
                                    )
                                }
                                onBack()
                            },
                            modifier = Modifier.pressPop3D(shape = CircleShape)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Save and Back")
                        }
                    },
                    actions = {
                        // Favorite/Pinned buttons
                        IconButton(
                            onClick = { isPinned = !isPinned },
                            modifier = Modifier.pressPop3D(shape = CircleShape)
                        ) {
                            Icon(
                                Icons.Default.PushPin,
                                contentDescription = "Pin",
                                tint = if (isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                            )
                        }
                        IconButton(
                            onClick = { isFavorite = !isFavorite },
                            modifier = Modifier.pressPop3D(shape = CircleShape)
                        ) {
                            Icon(
                                if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                contentDescription = "Favorite",
                                tint = if (isFavorite) Color.Red else MaterialTheme.colorScheme.outline
                            )
                        }

                        // Theme switch
                        IconButton(
                            onClick = { isDarkTheme = !isDarkTheme },
                            modifier = Modifier.pressPop3D(shape = CircleShape)
                        ) {
                            Icon(
                                imageVector = if (isDarkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                                contentDescription = "Switch Theme"
                            )
                        }

                        // Save manually
                        TextButton(
                            onClick = {
                                onSave(
                                    title.ifBlank { "Untitled Note" },
                                    contentText.text,
                                    colorAccent,
                                    reminderPlaceholder.takeIf { it.isNotEmpty() },
                                    isFavorite,
                                    isPinned,
                                    "User Save"
                                )
                                hasUnsavedChanges = false
                            },
                            modifier = Modifier.pressPop3D(shape = RoundedCornerShape(12.dp))
                        ) {
                            Text("Save", fontWeight = FontWeight.Bold)
                        }
                    }
                )
            },
            bottomBar = {
                // Formatting bar above virtual keyboard
                Surface(
                    tonalElevation = 0.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column {
                        // Quick accent selector
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Accent Theme:", style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                accentColors.forEach { colorStr ->
                                    val isSelected = colorAccent == colorStr
                                    Box(
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .size(20.dp)
                                            .pressPop3D(shape = CircleShape)
                                            .clip(CircleShape)
                                            .background(
                                                if (colorStr == "#FFFFFF") Color.LightGray else Color(
                                                    android.graphics.Color.parseColor(colorStr)
                                                )
                                            )
                                            .border(
                                                width = if (isSelected) 2.dp else 0.dp,
                                                color = MaterialTheme.colorScheme.primary,
                                                shape = CircleShape
                                            )
                                            .clickable { colorAccent = colorStr }
                                    )
                                }
                            }
                        }

                        HorizontalDivider()

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            // Undo & Redo
                            IconButton(
                                onClick = { triggerUndo() },
                                enabled = undoStack.size > 1,
                                modifier = Modifier.pressPop3D(shape = CircleShape, enabled = undoStack.size > 1)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo")
                            }
                            IconButton(
                                onClick = { triggerRedo() },
                                enabled = redoStack.isNotEmpty(),
                                modifier = Modifier.pressPop3D(shape = CircleShape, enabled = redoStack.isNotEmpty())
                            ) {
                                Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Redo")
                            }

                            VerticalDivider(modifier = Modifier.height(24.dp))

                            // Markdown symbols
                            TextButton(onClick = { insertFormatting("# ") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("H1") }
                            TextButton(onClick = { insertFormatting("## ") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("H2") }
                            TextButton(onClick = { insertFormatting("**", "**") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("B") }
                            TextButton(onClick = { insertFormatting("*", "*") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("I") }
                            TextButton(onClick = { insertFormatting("<u>", "</u>") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("U") }
                            TextButton(onClick = { insertFormatting("- ") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("Bullet") }
                            TextButton(onClick = { insertFormatting("1. ") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("123") }
                            TextButton(onClick = { insertFormatting("- [ ] ") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("Task") }
                            TextButton(onClick = { insertFormatting("> ") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("Quote") }
                            TextButton(onClick = { insertFormatting("`", "`") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("Code") }
                            TextButton(onClick = { insertFormatting("\n---\n") }, modifier = Modifier.pressPop3D(shape = RoundedCornerShape(10.dp))) { Text("Line") }
                        }
                    }
                }
            }
        ) { paddingValues ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .background(MaterialTheme.colorScheme.background)
            ) {
                if (isTabletLayout) {
                    // Split Screen: Editor on Left, Rendered Live Preview on Right
                    Row(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.weight(1f)) {
                            EditorField(
                                value = contentText,
                                onValueChange = { contentText = it },
                                reminder = reminderPlaceholder,
                                onReminderChange = { reminderPlaceholder = it }
                            )
                        }

                        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.5f))
                        ) {
                            LiveMarkdownPreview(markdownText = contentText.text)
                        }
                    }
                } else {
                    // Mobile View: Toggle between Editor or Preview
                    Column(modifier = Modifier.fillMaxSize()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surface),
                            horizontalArrangement = Arrangement.Center
                        ) {
                            TabRow(selectedTabIndex = if (showPreviewOnlyOnPhone) 1 else 0) {
                                Tab(
                                    selected = !showPreviewOnlyOnPhone,
                                    onClick = { showPreviewOnlyOnPhone = false }
                                ) {
                                    Text("Editor", modifier = Modifier.padding(12.dp))
                                }
                                Tab(
                                    selected = showPreviewOnlyOnPhone,
                                    onClick = { showPreviewOnlyOnPhone = true }
                                ) {
                                    Text("Preview", modifier = Modifier.padding(12.dp))
                                }
                            }
                        }

                        if (showPreviewOnlyOnPhone) {
                            LiveMarkdownPreview(markdownText = contentText.text)
                        } else {
                            EditorField(
                                value = contentText,
                                onValueChange = { contentText = it },
                                reminder = reminderPlaceholder,
                                onReminderChange = { reminderPlaceholder = it }
                            )
                        }
                    }
                }

                // Floating version history sheet button on top of the preview/editor
                var showHistorySheet by remember { mutableStateOf(false) }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(16.dp)
                ) {
                    FloatingActionButton(
                        onClick = { showHistorySheet = true },
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        elevation = FloatingActionButtonDefaults.elevation(
                            defaultElevation = 0.dp,
                            pressedElevation = 0.dp,
                            focusedElevation = 0.dp,
                            hoveredElevation = 0.dp
                        ),
                        modifier = Modifier.pressPop3D(shape = RoundedCornerShape(16.dp))
                    ) {
                        Icon(Icons.Default.History, contentDescription = "Version History")
                    }
                }

                if (showHistorySheet) {
                    ModalBottomSheet(
                        onDismissRequest = { showHistorySheet = false },
                        containerColor = MaterialTheme.colorScheme.background,
                        tonalElevation = 0.dp,
                        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn)
                    ) {
                        VersionHistorySheet(
                            versions = contentPayload?.versions ?: emptyList(),
                            onRestore = { version ->
                                onRestoreVersion(version)
                                showHistorySheet = false
                            },
                            onDismiss = { showHistorySheet = false }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun EditorField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    reminder: String,
    onReminderChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        // Optional Reminder Accent (Metadata only)
        OutlinedTextField(
            value = reminder,
            onValueChange = onReminderChange,
            leadingIcon = { Icon(Icons.Default.NotificationsActive, contentDescription = null) },
            placeholder = { Text("Reminder description (metadata)...") },
            textStyle = MaterialTheme.typography.bodySmall,
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
        )

        // Main Body Editor
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = { Text("Write something beautiful in Markdown...") },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences
            ),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                disabledContainerColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent
            ),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .testTag("note_body_input")
        )
    }
}

@Composable
fun LiveMarkdownPreview(
    markdownText: String,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp)
    ) {
        if (markdownText.isBlank()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "Nothing to preview.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    style = MaterialTheme.typography.bodyLarge
                )
            }
            return
        }

        // Extremely simple parser line-by-line
        val lines = markdownText.split("\n")
        var inCodeBlock = false
        val codeLines = mutableListOf<String>()

        lines.forEach { line ->
            if (line.startsWith("```")) {
                if (inCodeBlock) {
                    // Render current block
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Text(
                            text = codeLines.joinToString("\n"),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                    codeLines.clear()
                    inCodeBlock = false
                } else {
                    inCodeBlock = true
                }
                return@forEach
            }

            if (inCodeBlock) {
                codeLines.add(line)
                return@forEach
            }

            when {
                line.startsWith("# ") -> {
                    Text(
                        text = line.removePrefix("# "),
                        style = MaterialTheme.typography.headlineLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(vertical = 6.dp)
                    )
                }
                line.startsWith("## ") -> {
                    Text(
                        text = line.removePrefix("## "),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
                line.startsWith("> ") -> {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Text(
                            text = line.removePrefix("> "),
                            style = MaterialTheme.typography.bodyMedium,
                            fontStyle = FontStyle.Italic,
                            modifier = Modifier
                                .padding(12.dp)
                                .border(
                                    width = 2.dp,
                                    color = MaterialTheme.colorScheme.primary,
                                    shape = RoundedCornerShape(2.dp)
                                )
                                .padding(start = 8.dp)
                        )
                    }
                }
                line.startsWith("---") -> {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                }
                line.startsWith("- [ ] ") -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(vertical = 2.dp)
                    ) {
                        Checkbox(checked = false, onCheckedChange = {})
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(line.removePrefix("- [ ] "), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                line.startsWith("- [x] ") -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(vertical = 2.dp)
                    ) {
                        Checkbox(checked = true, onCheckedChange = {})
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = line.removePrefix("- [x] "),
                            style = MaterialTheme.typography.bodyMedium.copy(
                                textDecoration = TextDecoration.LineThrough,
                                color = MaterialTheme.colorScheme.outline
                            )
                        )
                    }
                }
                line.startsWith("- ") || line.startsWith("* ") -> {
                    Row(modifier = Modifier.padding(vertical = 2.dp)) {
                        Text("•  ", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                        Text(line.removePrefix("- ").removePrefix("* "), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                else -> {
                    // Standard text block, apply inline bold/italic
                    Text(
                        text = parseInlineMarkdown(line),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }
        }
    }
}

private fun parseInlineMarkdown(text: String): androidx.compose.ui.text.AnnotatedString {
    return buildAnnotatedString {
        // This is a naive but functional inline bold/italic renderer
        var currentText = text
        // Bold double asterisks
        val boldRegex = "\\*\\*(.*?)\\*\\*".toRegex()
        var match = boldRegex.find(currentText)
        var cursor = 0
        while (match != null) {
            val start = match.range.first
            val end = match.range.last + 1
            append(currentText.substring(cursor, start))
            pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            append(match.groupValues[1])
            pop()
            cursor = end
            match = boldRegex.find(currentText, cursor)
        }
        append(currentText.substring(cursor))
    }
}

@Composable
fun VersionHistorySheet(
    versions: List<NoteVersion>,
    onRestore: (NoteVersion) -> Unit,
    onDismiss: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(20.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Version History", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.pressPop3D(shape = CircleShape)
            ) {
                Icon(Icons.Default.Close, contentDescription = "Close")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (versions.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(100.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("No previous saved versions.", style = MaterialTheme.typography.bodySmall)
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                items(versions.reversed()) { version ->
                    val date = SimpleDateFormat("MMM d, yyyy - HH:mm:ss", Locale.getDefault()).format(Date(version.timestamp))
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Version ${version.versionNumber}", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                                Text(date, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                                Text(version.modificationSummary, style = MaterialTheme.typography.bodySmall)
                            }
                            Button(
                                onClick = { onRestore(version) },
                                shape = RoundedCornerShape(14.dp),
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                            ) {
                                Text("Restore")
                            }
                        }
                    }
                }
            }
        }
    }
}
