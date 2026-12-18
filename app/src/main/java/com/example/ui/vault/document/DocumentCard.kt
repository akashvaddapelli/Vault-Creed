package com.example.ui.vault.document

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.webvault.RecentlyDeletedRetention
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import androidx.compose.foundation.background
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Label
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.ui.graphics.Color

/**
 * Adaptive Material 3 Card Component for Document Vault Items.
 *
 * Responsibilities:
 * - Displays color-coded document type icon and extension badge.
 * - Displays sanitized display name, file size, formatted modified date, and collection badge.
 * - Displays pinned badge and custom label tags.
 * - Supports favorite toggle, pin toggle, label management, collection change, and multi-selection checkbox.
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
    onFavoriteToggled: (VaultItemPayload.Document) -> Unit,
    onPinToggled: ((VaultItemPayload.Document) -> Unit)? = null,
    onChangeCollectionRequested: ((VaultItemPayload.Document) -> Unit)? = null,
    onManageLabelsRequested: ((VaultItemPayload.Document) -> Unit)? = null,
    onSelectionToggled: (BaseVaultItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val item = payload.metadata
    val docType = payload.documentType
    val iconColor = DocumentIcons.getDocumentColor(docType)
    val docIcon = DocumentIcons.getDocumentIcon(docType)
    val formattedSize = formatFileSize(item.sizeBytes)
    val formattedDate = formatDate(item.modifiedAt)

    var isMenuExpanded by remember { mutableStateOf(false) }

    val interactionSource = remember { MutableInteractionSource() }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(12.dp))
            .testTag("document_card_${item.id}")
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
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
        border = BorderStroke(
            if (isSelected) 2.dp else 1.dp,
            if (isSelected) MaterialTheme.colorScheme.primary else SoftDivider
        ),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
            } else if (item.isPinned) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.15f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            if (item.isPinned) {
                                Icon(
                                    imageVector = Icons.Default.PushPin,
                                    contentDescription = "Pinned",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .size(16.dp)
                                        .padding(end = 4.dp)
                                )
                            }
                            Text(
                                text = item.displayName,
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.SemiBold
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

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

                        if (payload.documentCategory.isNotBlank()) {
                            Text(
                                text = "•",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                            Text(
                                text = payload.documentCategory,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                                fontWeight = FontWeight.Medium
                            )
                        }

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

                    if (item.status == VaultItemStatus.TRASHED) {
                        Spacer(modifier = Modifier.height(4.dp))
                        val daysLabel = RecentlyDeletedRetention.formatDaysLeftLabel(
                            item.deletedAt ?: item.modifiedAt
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.errorContainer
                        ) {
                            Text(
                                text = daysLabel,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(4.dp))

                // Favorite Button
                IconButton(
                    onClick = { onFavoriteToggled(payload) },
                    modifier = Modifier
                        .pressPop3D(shape = CircleShape)
                        .testTag("document_favorite_button_${item.id}")
                ) {
                    Icon(
                        imageVector = if (item.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        contentDescription = if (item.isFavorite) "Unfavorite Document" else "Favorite Document",
                        tint = if (item.isFavorite) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
                    )
                }

                // Options Menu
                Box {
                    IconButton(
                        onClick = { isMenuExpanded = true },
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .testTag("document_menu_button_${item.id}")
                    ) {
                        Icon(imageVector = Icons.Default.MoreVert, contentDescription = "More Options")
                    }
                    DropdownMenu(
                        expanded = isMenuExpanded,
                        onDismissRequest = { isMenuExpanded = false }
                    ) {
                        onPinToggled?.let { pinFunc ->
                            DropdownMenuItem(
                                text = { Text(if (item.isPinned) "Unpin Document" else "Pin Document") },
                                onClick = {
                                    pinFunc(payload)
                                    isMenuExpanded = false
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (item.isPinned) Icons.Outlined.PushPin else Icons.Default.PushPin,
                                        contentDescription = null
                                    )
                                }
                            )
                        }

                        onChangeCollectionRequested?.let { colFunc ->
                            DropdownMenuItem(
                                text = { Text("Change Collection") },
                                onClick = {
                                    colFunc(payload)
                                    isMenuExpanded = false
                                },
                                leadingIcon = {
                                    Icon(imageVector = Icons.Default.FolderSpecial, contentDescription = null)
                                }
                            )
                        }

                        onManageLabelsRequested?.let { labelFunc ->
                            DropdownMenuItem(
                                text = { Text("Manage Labels") },
                                onClick = {
                                    labelFunc(payload)
                                    isMenuExpanded = false
                                },
                                leadingIcon = {
                                    Icon(imageVector = Icons.Default.Label, contentDescription = null)
                                }
                            )
                        }
                    }
                }
            }

            // Tags / Labels Row
            if (item.tags.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    item.tags.take(4).forEach { tag ->
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f),
                            modifier = Modifier.padding(vertical = 2.dp)
                        ) {
                            Text(
                                text = "#${tag.name}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                    if (item.tags.size > 4) {
                        Text(
                            text = "+${item.tags.size - 4}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterVertically)
                        )
                    }
                }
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
