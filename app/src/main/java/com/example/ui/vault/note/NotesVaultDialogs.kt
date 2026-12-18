package com.example.ui.vault.note

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.pressPop3D

@Composable
fun NoteStatisticsDialog(
    stats: NotesVaultStatistics,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        title = { Text("Secure Notes Statistics") },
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
                    Text("Total Notes:", fontWeight = FontWeight.Bold)
                    Text("${stats.totalCount}")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Total Words:", fontWeight = FontWeight.Bold)
                    Text("${stats.totalWords}")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Total Characters:", fontWeight = FontWeight.Bold)
                    Text("${stats.totalCharacters}")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Total Reading Time:", fontWeight = FontWeight.Bold)
                    Text("${stats.totalReadingTimeMinutes} mins")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Average Length:", fontWeight = FontWeight.Bold)
                    Text("${String.format("%.1f", stats.averageLengthWords)} words")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Pinned Notes:", fontWeight = FontWeight.Bold)
                    Text("${stats.pinnedCount}")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Favorite Notes:", fontWeight = FontWeight.Bold)
                    Text("${stats.favoritesCount}")
                }

                if (stats.largestNotes.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Largest Notes:", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyMedium)
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 120.dp)
                    ) {
                        items(stats.largestNotes) { note ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(note.title, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                                Text("${note.sizeBytes} B", style = MaterialTheme.typography.bodySmall)
                            }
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
fun NoteDeleteConfirmationDialog(
    title: String,
    isPermanent: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.colorScheme.background,
        tonalElevation = 0.dp,
        title = { Text(if (isPermanent) "Delete Note Permanently" else "Move to Recently deleted") },
        text = {
            Text(
                if (isPermanent) {
                    "Are you sure you want to permanently delete \"$title\"? This action cannot be undone and will permanently erase all version histories."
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
