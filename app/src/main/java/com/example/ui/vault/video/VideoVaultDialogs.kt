package com.example.ui.vault.video

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.model.VaultTag
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import java.util.Locale

data class VideoVaultStatistics(
    val totalVideos: Int = 0,
    val totalSizeBytes: Long = 0L,
    val totalDurationMs: Long = 0L,
    val favoritesCount: Int = 0,
    val pinnedCount: Int = 0,
    val resolutionBreakdown: Map<String, Int> = emptyMap(),
    val codecBreakdown: Map<String, Int> = emptyMap(),
    val collectionsCount: Map<String, Int> = emptyMap(),
    val averageResolution: String = "1080p",
    val averageDurationSecs: Long = 0L,
    val largestVideoName: String = "N/A",
    val largestVideoSize: Long = 0L
)

@Composable
fun VideoStatisticsDialog(
    statistics: VideoVaultStatistics,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        icon = { Icon(imageVector = Icons.Default.Analytics, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        title = { Text("Video Vault Statistics", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)) },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item {
                    Text("Overview", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(4.dp))
                    StatItemRow(Icons.Default.Movie, "Total Videos", "${statistics.totalVideos}")
                    StatItemRow(Icons.Default.SdStorage, "Total Encrypted Storage", formatFileSize(statistics.totalSizeBytes))
                    StatItemRow(Icons.Default.Timer, "Total Duration", formatDuration(statistics.totalDurationMs))
                    StatItemRow(Icons.Default.Favorite, "Favorites", "${statistics.favoritesCount}")
                    StatItemRow(Icons.Default.PushPin, "Pinned Videos", "${statistics.pinnedCount}")
                }

                item {
                    Divider()
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Resolution Breakdown", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(4.dp))
                    if (statistics.resolutionBreakdown.isEmpty()) {
                        Text("No resolution data available", style = MaterialTheme.typography.bodySmall)
                    } else {
                        statistics.resolutionBreakdown.forEach { (res, count) ->
                            StatItemRow(Icons.Default.HighQuality, res, "$count video(s)")
                        }
                    }
                }

                item {
                    Divider()
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("Top Metrics", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(4.dp))
                    StatItemRow(Icons.Default.AspectRatio, "Avg. Resolution", statistics.averageResolution)
                    StatItemRow(Icons.Default.Schedule, "Avg. Duration", "${statistics.averageDurationSecs}s")
                    if (statistics.largestVideoSize > 0) {
                        StatItemRow(Icons.Default.Straighten, "Largest Video", "${statistics.largestVideoName} (${formatFileSize(statistics.largestVideoSize)})")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .pressPop3D(shape = RoundedCornerShape(12.dp))
                    .testTag("close_video_stats_dialog")
            ) {
                Text("Close")
            }
        }
    )
}

@Composable
private fun StatItemRow(icon: ImageVector, label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.width(8.dp))
            Text(label, style = MaterialTheme.typography.bodyMedium)
        }
        Text(value, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.primary)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoCollectionPickerDialog(
    currentCollection: String,
    availableCollections: List<String>,
    onCollectionSelected: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var customInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        title = { Text("Assign Video Collection") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Select an existing collection or type a new name:", style = MaterialTheme.typography.bodySmall)

                OutlinedTextField(
                    value = customInput,
                    onValueChange = { customInput = it },
                    label = { Text("New Collection Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Divider()

                LazyColumn(modifier = Modifier.heightIn(max = 200.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(availableCollections) { col ->
                        Surface(
                            onClick = { onCollectionSelected(col) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .pressPop3D(shape = RoundedCornerShape(8.dp)),
                            shape = RoundedCornerShape(8.dp),
                            tonalElevation = 0.dp,
                            shadowElevation = 0.dp,
                            border = BorderStroke(1.dp, SoftDivider),
                            color = if (col.equals(currentCollection, ignoreCase = true)) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(imageVector = Icons.Default.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(col, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (customInput.isNotBlank()) onCollectionSelected(customInput.trim())
                },
                enabled = customInput.isNotBlank(),
                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(12.dp), enabled = customInput.isNotBlank())
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(12.dp))
            ) { Text("Cancel") }
        }
    )
}

@Composable
fun VideoLabelManagementDialog(
    currentTags: List<VaultTag>,
    onAddLabel: (String) -> Unit,
    onRemoveLabel: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var labelInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        title = { Text("Manage Video Labels") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = labelInput,
                        onValueChange = { labelInput = it },
                        label = { Text("Add Tag/Label") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(
                        onClick = {
                            if (labelInput.isNotBlank()) {
                                onAddLabel(labelInput.trim())
                                labelInput = ""
                            }
                        },
                        enabled = labelInput.isNotBlank(),
                        modifier = Modifier.pressPop3D(shape = CircleShape, enabled = labelInput.isNotBlank())
                    ) {
                        Icon(imageVector = Icons.Default.Add, contentDescription = "Add Label")
                    }
                }

                if (currentTags.isNotEmpty()) {
                    Text("Current Labels:", style = MaterialTheme.typography.labelSmall)
                    FlowRowLayout(
                        items = currentTags,
                        onRemove = { onRemoveLabel(it.id) }
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.pressPop3D(shape = RoundedCornerShape(12.dp))
            ) { Text("Done") }
        }
    )
}

@Composable
private fun FlowRowLayout(items: List<VaultTag>, onRemove: (VaultTag) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach { tag ->
            InputChip(
                selected = true,
                onClick = { onRemove(tag) },
                label = { Text(tag.name) },
                trailingIcon = { Icon(imageVector = Icons.Default.Close, contentDescription = "Remove", modifier = Modifier.size(14.dp)) },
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

private fun formatDuration(durationMs: Long): String {
    if (durationMs <= 0) return "0s"
    val totalSecs = durationMs / 1000
    val secs = totalSecs % 60
    val mins = (totalSecs / 60) % 60
    val hours = totalSecs / 3600

    return if (hours > 0) {
        String.format(Locale.US, "%dh %dm %ds", hours, mins, secs)
    } else if (mins > 0) {
        String.format(Locale.US, "%dm %ds", mins, secs)
    } else {
        "${secs}s"
    }
}

private fun formatFileSize(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
        kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
        else -> "$bytes B"
    }
}
