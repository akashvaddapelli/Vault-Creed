package com.example.ui.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D

data class DashboardItem(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val testTag: String
)

data class DashboardOverviewSummary(
    val storageSubtitle: String = "Checking storage...",
    val favoritesCount: Int = 0,
    val recentCount: Int = 0,
    val totalVaultItems: Int = 0
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    onLockClicked: () -> Unit,
    onOpenVault: () -> Unit = {},
    onOpenStorageHealth: () -> Unit = {},
    onOpenFavoritesSearch: () -> Unit = {},
    onOpenRecentsSearch: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenAuditCenter: () -> Unit = {},
    onOpenAiAssistant: () -> Unit = {},
    overviewSummary: DashboardOverviewSummary = DashboardOverviewSummary()
) {
    val dashboardItems = remember(overviewSummary) {
        val vaultSubtitle = if (overviewSummary.totalVaultItems == 1) {
            "1 encrypted item"
        } else {
            "${overviewSummary.totalVaultItems} encrypted items"
        }
        val favoritesSubtitle = if (overviewSummary.favoritesCount == 1) {
            "1 starred item"
        } else {
            "${overviewSummary.favoritesCount} starred items"
        }
        val recentsSubtitle = if (overviewSummary.recentCount == 1) {
            "1 recent item"
        } else {
            "${overviewSummary.recentCount} recent items"
        }
        listOf(
            DashboardItem("Vault", vaultSubtitle, Icons.Default.Lock, "dashboard_vault_card"),
            DashboardItem("Storage Used", overviewSummary.storageSubtitle, Icons.Default.PieChart, "dashboard_storage_card"),
            DashboardItem("Favorites", favoritesSubtitle, Icons.Default.Star, "dashboard_favorites_card"),
            DashboardItem("Recent Files", recentsSubtitle, Icons.Default.Schedule, "dashboard_recents_card"),
            DashboardItem("Settings", "App preferences & security", Icons.Default.Settings, "dashboard_settings_card"),
            DashboardItem("Audit Logs", "Examine security event logs", Icons.Default.Shield, "dashboard_audit_card")
        )
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Shield,
                            contentDescription = null,
                            tint = com.example.ui.theme.GoldSecurity,
                            modifier = Modifier.size(24.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Vault Creed",
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontWeight = FontWeight.Bold
                            ),
                            color = com.example.ui.theme.MaroonBrand
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onLockClicked,
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .testTag("lock_dashboard_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = "Lock Vault",
                            tint = com.example.ui.theme.GoldSecurity
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(20.dp)
        ) {
            // Welcome Header
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, SoftDivider),
                color = com.example.ui.theme.SoftYellowHighlight.copy(alpha = 0.5f)
            ) {
                Row(
                    modifier = Modifier.padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(com.example.ui.theme.GoldSecurity),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = com.example.ui.theme.LuxuryWhite,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(16.dp))
                    Column {
                        Text(
                            text = "Welcome",
                            style = MaterialTheme.typography.headlineSmall.copy(
                                fontWeight = FontWeight.Bold
                            ),
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Text(
                            text = "System session verified & active",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                text = "Overview & Modules",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground
            )

            Spacer(modifier = Modifier.height(12.dp))

            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                items(dashboardItems) { item ->
                    val interactionSource = remember { MutableInteractionSource() }
                    Card(
                        onClick = {
                            when (item.title) {
                                "Vault" -> onOpenVault()
                                "Storage Used" -> onOpenStorageHealth()
                                "Favorites" -> onOpenFavoritesSearch()
                                "Recent Files" -> onOpenRecentsSearch()
                                "Settings" -> onOpenSettings()
                                "Audit Logs" -> onOpenAuditCenter()
                            }
                        },
                        interactionSource = interactionSource,
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(110.dp)
                            .pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(20.dp))
                            .testTag(item.testTag)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.SpaceBetween
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = item.title,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(28.dp)
                            )
                            Column {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.Bold
                                    )
                                )
                                Text(
                                    text = item.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                item(span = { GridItemSpan(2) }) {
                    val aiInteractionSource = remember { MutableInteractionSource() }
                    Card(
                        onClick = onOpenAiAssistant,
                        interactionSource = aiInteractionSource,
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                        ),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 84.dp)
                            .pressPop3D(interactionSource = aiInteractionSource, shape = RoundedCornerShape(20.dp))
                            .testTag("dashboard_ai_assistant_card")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.secondary),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AutoAwesome,
                                    contentDescription = "AI Security Assistant",
                                    tint = MaterialTheme.colorScheme.onSecondary,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "AI Security Assistant",
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = "Gemini-powered security guidance & posture check",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                                )
                            }
                            Icon(
                                imageVector = Icons.Default.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                    }
                }
            }
        }
    }
}
