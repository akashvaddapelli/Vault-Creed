package com.example.ui.vault.document

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultItemPayload
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Adaptive Material 3 Card Component for Document Vault Items.
 *
 * Responsibilities:
 * - Displays color-coded document type icon and extension badge.
 * - Displays sanitized display name, file size, and formatted modified date.
 * - Supports favorite toggle and multi-selection checkbox.
 * - Supports click to open in [SecureDocumentViewer] and long-click for multi-selection.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DocumentCard(
    payload: VaultItemPayload.Document,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
    onCardClicked: (BaseVaultItem) -> Unit,
    onLongClicked: (BaseVaultItem) -> Unit,
    onFavoriteToggled: (BaseVaultItem) -> Unit,
    onSelectionToggled: (BaseVaultItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val item = payload.metadata
    val docType = payload.documentType
    val iconColor = DocumentIcons.getDocumentColor(docType)
    val docIcon = DocumentIcons.getDocumentIcon(docType)
    val formattedSize = formatFileSize(item.sizeBytes)
    val formattedDate = formatDate(item.modifiedAt)

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("document_card_${item.id}")
            .combinedClickable(
                onClick = {
                    if (isSelectionMode) {
                        onSelectionToggled(item)
                    } else {
                        onCardClicked(item)
                    }
                },
                onLongClick = { onLongClicked(item) }
            ),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Selection Checkbox in selection mode
            if (isSelectionMode) {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = { onSelectionToggled(item) },
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .testTag("document_checkbox_${item.id}")
                )
            }

            // Document Type Icon
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = iconColor.copy(alpha = 0.12f),
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = docIcon,
                        contentDescription = docType.name,
                        tint = iconColor,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            // Document Details
            Column(
                modifier = Modifier.weight(1f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.SemiBold
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )

                    Spacer(modifier = Modifier.width(6.dp))

                    DocumentIcons.ExtensionBadge(
                        extension = payload.extension.ifEmpty { docType.name },
                        documentType = docType
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = formattedSize,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Text(
                        text = "•",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline
                    )

                    Text(
                        text = formattedDate,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (payload.pageCount != null && payload.pageCount > 0) {
                        Text(
                            text = "•",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                        Text(
                            text = "${payload.pageCount} pgs",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Favorite Button
            IconButton(
                onClick = { onFavoriteToggled(item) },
                modifier = Modifier.testTag("document_favorite_button_${item.id}")
            ) {
                Icon(
                    imageVector = if (item.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    contentDescription = if (item.isFavorite) "Unfavorite Document" else "Favorite Document",
                    tint = if (item.isFavorite) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
                )
            }
        }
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
        kb >= 1.0 -> String.format(Locale.US, "%.1f KB", kb)
        else -> "$bytes B"
    }
}

private fun formatDate(timeMs: Long): String {
    if (timeMs <= 0) return "Unknown"
    val sdf = SimpleDateFormat("MMM d, yyyy", Locale.US)
    return sdf.format(Date(timeMs))
}
