package com.example.ui.audit

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLog
import com.example.data.storage.model.AuditLogSeverity
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AuditCenterScreen(
    viewModel: AuditCenterViewModel,
    onBackClicked: () -> Unit
) {
    val logs by viewModel.filteredLogs.collectAsState()
    val filters by viewModel.filters.collectAsState()

    var showFilters by remember { mutableStateOf(false) }
    var showPurgeDropdown by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Security Audit Center", fontWeight = FontWeight.Bold) },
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
                        onClick = { showFilters = !showFilters },
                        modifier = Modifier.pressPop3D(shape = CircleShape)
                    ) {
                        Icon(
                            imageVector = if (showFilters) Icons.Default.FilterListOff else Icons.Default.FilterList,
                            contentDescription = "Filter logs",
                            tint = if (showFilters) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Box {
                        IconButton(
                            onClick = { showPurgeDropdown = true },
                            modifier = Modifier.pressPop3D(shape = CircleShape)
                        ) {
                            Icon(Icons.Default.DeleteSweep, contentDescription = "Purge logs")
                        }
                        DropdownMenu(expanded = showPurgeDropdown, onDismissRequest = { showPurgeDropdown = false }) {
                            DropdownMenuItem(
                                text = { Text("Purge older than 7 Days") },
                                onClick = {
                                    viewModel.purgeLogs(7)
                                    showPurgeDropdown = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Purge older than 30 Days") },
                                onClick = {
                                    viewModel.purgeLogs(30)
                                    showPurgeDropdown = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Purge All Logs") },
                                onClick = {
                                    viewModel.purgeLogs(0)
                                    showPurgeDropdown = false
                                }
                            )
                        }
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            // Search Input
            OutlinedTextField(
                value = filters.searchQuery,
                onValueChange = { viewModel.setSearchQuery(it) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Search security logs...") },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("audit_search_field"),
                shape = RoundedCornerShape(24.dp),
                singleLine = true
            )

            // Dynamic Filters Expandable Panel
            AnimatedVisibility(visible = showFilters) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, SoftDivider),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Filter Logs", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            TextButton(
                                onClick = { viewModel.clearFilters() },
                                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                            ) {
                                Text("Reset")
                            }
                        }

                        // Severity Filters Chips Row
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            InputChip(
                                selected = filters.severity == null,
                                onClick = { viewModel.setSeverityFilter(null) },
                                label = { Text("All") },
                                elevation = InputChipDefaults.inputChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(8.dp))
                            )
                            AuditLogSeverity.values().forEach { severity ->
                                InputChip(
                                    selected = filters.severity == severity,
                                    onClick = { viewModel.setSeverityFilter(severity) },
                                    label = { Text(severity.name) },
                                    elevation = InputChipDefaults.inputChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(8.dp))
                                )
                            }
                        }

                        // Event Type Filters Dropdown Selection Row
                        var showTypeDropdown by remember { mutableStateOf(false) }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Event Type:", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                            Box {
                                OutlinedButton(
                                    onClick = { showTypeDropdown = true },
                                    border = BorderStroke(1.dp, SoftDivider),
                                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                                ) {
                                    Text(filters.eventType?.name?.lowercase()?.capitalize() ?: "All Events")
                                    Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                                }
                                DropdownMenu(expanded = showTypeDropdown, onDismissRequest = { showTypeDropdown = false }) {
                                    DropdownMenuItem(
                                        text = { Text("All Events") },
                                        onClick = {
                                            viewModel.setEventTypeFilter(null)
                                            showTypeDropdown = false
                                        }
                                    )
                                    AuditEventType.values().forEach { event ->
                                        DropdownMenuItem(
                                            text = { Text(event.name.lowercase().capitalize()) },
                                            onClick = {
                                                viewModel.setEventTypeFilter(event)
                                                showTypeDropdown = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Real-time Logs List
            if (logs.isEmpty()) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Icon(Icons.Default.VerifiedUser, contentDescription = null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.outline)
                        Spacer(modifier = Modifier.height(16.dp))
                        Text("No log events recorded matching filters.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.outline)
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(logs, key = { it.id }) { log ->
                        AuditLogItemCard(log = log)
                    }
                }
            }
        }
    }
}

@Composable
fun AuditLogItemCard(log: AuditLog) {
    var expanded by remember { mutableStateOf(false) }

    val (severityColor, severityIcon) = when (log.severity) {
        AuditLogSeverity.INFO -> Color(0xFF2196F3) to Icons.Default.Info
        AuditLogSeverity.WARNING -> Color(0xFFFF9800) to Icons.Default.Warning
        AuditLogSeverity.ERROR -> Color(0xFFE53935) to Icons.Default.Error
        AuditLogSeverity.CRITICAL -> Color(0xFF8E24AA) to Icons.Default.GppBad
    }

    val interactionSource = remember { MutableInteractionSource() }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp))
            .clickable(interactionSource = interactionSource, indication = null) { expanded = !expanded }
            .testTag("audit_log_card_${log.id}"),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, SoftDivider),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(severityColor.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(severityIcon, contentDescription = null, tint = severityColor, modifier = Modifier.size(18.dp))
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = log.eventType.name.lowercase().capitalize(),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = severityColor
                        )
                        Text(
                            text = formatTimestamp(log.timestamp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                    Text(
                        text = log.description,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Actor: ${log.actorId}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline
                    )
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(modifier = Modifier.padding(top = 8.dp)) {
                    Divider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Metadata Schema:", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)
                    ) {
                        Text(
                            text = log.metadataJson ?: "{\n  \"actor\": \"${log.actorId}\",\n  \"event_id\": \"${log.id}\"\n}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            }
        }
    }
}

fun String.capitalize(): String {
    return this.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
}

fun formatTimestamp(timestamp: Long): String {
    val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
    return sdf.format(java.util.Date(timestamp))
}
