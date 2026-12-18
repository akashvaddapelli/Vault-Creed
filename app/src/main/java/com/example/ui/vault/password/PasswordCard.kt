package com.example.ui.vault.password

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.VaultItemPayload
import com.example.data.model.VaultItemStatus
import com.example.data.vault.password.ExpiryStatus
import com.example.data.vault.password.PasswordExpiry
import com.example.data.webvault.RecentlyDeletedRetention
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Material 3 List Item Card for Password Vault.
 * Features:
 * - Avatar placeholder with deterministic background color
 * - Title, username, and category tag
 * - Password strength & duplicate reuse warning badges
 * - Favorite star toggle button
 * - Selection mode checkbox overlay
 * - AES-256 hardware lock badge & Expiry Status indicator
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PasswordCard(
    item: VaultItemPayload.Password,
    isSelected: Boolean = false,
    isSelectionMode: Boolean = false,
    isReused: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onFavoriteClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val formattedDate = remember(item.metadata.modifiedAt) {
        val sdf = SimpleDateFormat("MMM dd, yyyy", Locale.getDefault())
        sdf.format(Date(item.metadata.modifiedAt))
    }

    val initial = remember(item.metadata.title) {
        item.metadata.title.trim().take(1).uppercase(Locale.getDefault()).ifEmpty { "P" }
    }

    val avatarBgColor = remember(item.metadata.title) {
        val colors = listOf(
            Color(0xFF1E88E5), Color(0xFF43A047), Color(0xFFE53935), Color(0xFF8E24AA),
            Color(0xFFFB8C00), Color(0xFF00ACC1), Color(0xFF3949AB), Color(0xFF00897B)
        )
        val index = (item.metadata.title.hashCode() and Int.MAX_VALUE) % colors.size
        colors[index]
    }

    val (strengthColor, strengthLabel) = remember(item.passwordStrength) {
        when (item.passwordStrength.lowercase(Locale.getDefault())) {
            "very weak" -> Color(0xFFD32F2F) to "Very Weak"
            "weak" -> Color(0xFFF57C00) to "Weak"
            "medium" -> Color(0xFFFBC02D) to "Medium"
            "strong" -> Color(0xFF388E3C) to "Strong"
            "very strong" -> Color(0xFF1B5E20) to "Very Strong"
            else -> Color(0xFF757575) to item.passwordStrength
        }
    }

    val expiryStatus = remember(item.metadata.modifiedAt, item.expiryIntervalDays) {
        PasswordExpiry.calculateStatus(item.metadata.modifiedAt, item.expiryIntervalDays)
    }

    val isFavorite = item.metadata.isFavorite
    val interactionSource = remember { MutableInteractionSource() }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(16.dp))
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            )
            .testTag("password_card_${item.metadata.id}"),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            if (isSelected) 2.dp else 1.dp,
            if (isSelected) MaterialTheme.colorScheme.primary else SoftDivider
        ),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSelectionMode) {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = { onClick() },
                    modifier = Modifier.testTag("password_card_checkbox_${item.metadata.id}")
                )
                Spacer(modifier = Modifier.width(12.dp))
            } else {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(avatarBgColor),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = initial,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    )
                }
                Spacer(modifier = Modifier.width(14.dp))
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = item.metadata.title.ifEmpty { "Untitled Credential" },
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    Spacer(modifier = Modifier.width(8.dp))

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isReused) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = Color(0xFFFFEBEE),
                                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE53935))
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Warning,
                                        contentDescription = "Reused Password Warning",
                                        tint = Color(0xFFE53935),
                                        modifier = Modifier.size(10.dp)
                                    )
                                    Spacer(modifier = Modifier.width(2.dp))
                                    Text(
                                        text = "Reused",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, fontWeight = FontWeight.Bold),
                                        color = Color(0xFFE53935)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                        }

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = strengthColor.copy(alpha = 0.15f),
                            border = androidx.compose.foundation.BorderStroke(1.dp, strengthColor.copy(alpha = 0.4f))
                        ) {
                            Text(
                                text = strengthLabel,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp
                                ),
                                color = strengthColor,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.categoryName.isNotBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
                        ) {
                            Text(
                                text = item.categoryName,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                    }

                    if (item.username.isNotBlank()) {
                        Text(
                            text = item.username,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    } else if (item.email.isNotBlank()) {
                        Text(
                            text = item.email,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Modified $formattedDate",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                        if (expiryStatus == ExpiryStatus.EXPIRED) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "• Expired",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (item.metadata.status == VaultItemStatus.TRASHED) {
                            Spacer(modifier = Modifier.width(6.dp))
                            val daysLabel = RecentlyDeletedRetention.formatDaysLeftLabel(
                                item.metadata.deletedAt ?: item.metadata.modifiedAt
                            )
                            Text(
                                text = "• $daysLabel",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = "AES-256 Encrypted",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        Text(
                            text = "AES-256",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            if (!isSelectionMode) {
                Spacer(modifier = Modifier.width(8.dp))
                IconButton(
                    onClick = { onFavoriteClick?.invoke() },
                    modifier = Modifier
                        .pressPop3D(shape = CircleShape)
                        .testTag("password_card_favorite_${item.metadata.id}")
                ) {
                    Icon(
                        imageVector = if (isFavorite) Icons.Default.Star else Icons.Outlined.FavoriteBorder,
                        contentDescription = if (isFavorite) "Unfavorite" else "Favorite",
                        tint = if (isFavorite) Color(0xFFFFD700) else MaterialTheme.colorScheme.outline
                    )
                }
            }
        }
    }
}
