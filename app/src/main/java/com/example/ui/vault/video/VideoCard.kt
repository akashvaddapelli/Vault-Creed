package com.example.ui.vault.video

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.ThumbnailService
import com.example.data.webvault.RecentlyDeletedRetention
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Material 3 Video Vault Card displaying thumbnail, duration, resolution, size, favorite/pin badges,
 * collection label, and multi-selection support.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun VideoCard(
    payload: VaultItemPayload.Video,
    thumbnailService: ThumbnailService,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onCardClicked: () -> Unit,
    onLongClicked: () -> Unit,
    onFavoriteToggled: () -> Unit,
    onPinToggled: () -> Unit,
    onChangeCollectionRequested: () -> Unit,
    onManageLabelsRequested: () -> Unit,
    onSelectionToggled: () -> Unit,
    modifier: Modifier = Modifier
) {
    var thumbnailBitmap by remember { mutableStateOf<Bitmap?>(null) }

    // Load decrypted thumbnail
    LaunchedEffect(payload.metadata.id) {
        withContext(Dispatchers.IO) {
            val res = thumbnailService.getDecryptedThumbnailBitmap(payload.metadata.id)
            thumbnailBitmap = res.getOrNull()
        }
    }

    val interactionSource = remember { MutableInteractionSource() }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {
                    if (isSelectionMode) onSelectionToggled() else onCardClicked()
                },
                onLongClick = onLongClicked
            )
            .testTag("video_card_${payload.metadata.id}"),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(
            if (isSelected) 2.dp else 1.dp,
            if (isSelected) MaterialTheme.colorScheme.primary else SoftDivider
        ),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp)
    ) {
        Column {
            // Thumbnail Container
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .background(Color.Black.copy(alpha = 0.2f)),
                contentAlignment = Alignment.Center
            ) {
                if (thumbnailBitmap != null) {
                    Image(
                        bitmap = thumbnailBitmap!!.asImageBitmap(),
                        contentDescription = payload.metadata.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Movie,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
                        modifier = Modifier.size(48.dp)
                    )
                }

                // Play Icon Overlay Indicator
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .background(Color.Black.copy(alpha = 0.5f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = "Play",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }

                // Duration Badge (Bottom-Right)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = formatDuration(payload.durationMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Resolution Badge (Bottom-Left)
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.85f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = getResolutionBadge(payload.width, payload.height),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Pin Indicator (Top-Left)
                if (payload.metadata.isPinned) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                            .padding(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PushPin,
                            contentDescription = "Pinned",
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }

                // Multi-Selection Checkbox (Top-Right)
                if (isSelectionMode) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = { onSelectionToggled() },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp)
                    )
                }
            }

            // Info Content
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = payload.metadata.displayName,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    IconButton(
                        onClick = onFavoriteToggled,
                        modifier = Modifier.pressPop3D(shape = CircleShape)
                    ) {
                        Icon(
                            imageVector = if (payload.metadata.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = "Favorite Toggle",
                            tint = if (payload.metadata.isFavorite) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${formatFileSize(payload.metadata.sizeBytes)} • ${payload.codecPlaceholder.uppercase()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    val collection = payload.metadata.notes?.takeIf { it.isNotBlank() } ?: "Personal"
                    AssistChip(
                        onClick = onChangeCollectionRequested,
                        label = { Text(collection, style = MaterialTheme.typography.labelSmall) },
                        leadingIcon = {
                            Icon(imageVector = Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(12.dp))
                        },
                        elevation = AssistChipDefaults.assistChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier.pressPop3D(shape = RoundedCornerShape(8.dp))
                    )
                }

                if (payload.metadata.status == VaultItemStatus.TRASHED) {
                    Spacer(modifier = Modifier.height(6.dp))
                    val daysLabel = RecentlyDeletedRetention.formatDaysLeftLabel(
                        payload.metadata.deletedAt ?: payload.metadata.modifiedAt
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.errorContainer
                    ) {
                        Text(
                            text = daysLabel,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun formatDuration(durationMs: Long): String {
    if (durationMs <= 0) return "00:00"
    val totalSecs = durationMs / 1000
    val secs = totalSecs % 60
    val mins = (totalSecs / 60) % 60
    val hours = totalSecs / 3600

    return if (hours > 0) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

private fun getResolutionBadge(width: Int, height: Int): String {
    val minDim = minOf(width, height)
    val maxDim = maxOf(width, height)
    return when {
        maxDim >= 3840 || minDim >= 2160 -> "4K"
        maxDim >= 2560 || minDim >= 1440 -> "2K"
        maxDim >= 1920 || minDim >= 1080 -> "1080p"
        maxDim >= 1280 || minDim >= 720 -> "720p"
        maxDim >= 854 || minDim >= 480 -> "480p"
        else -> if (minDim > 0) "${minDim}p" else "SD"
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
