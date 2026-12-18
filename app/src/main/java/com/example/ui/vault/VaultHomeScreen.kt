package com.example.ui.vault

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.SecurityPreferences
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.contract.StorageHealthService
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.db.VaultLegacyClassifier
import com.example.data.storage.impl.StorageHealthServiceImpl
import com.example.data.storage.model.StorageHealthMetrics
import com.example.security.EnforceSecureWindowFlag
import com.example.security.SessionManager
import com.example.security.refreshVaultSessionOnInteraction
import com.example.ui.health.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultHomeScreen(
    onCategorySelected: (VaultCategoryType) -> Unit,
    onLockVault: () -> Unit,
    sessionManager: SessionManager? = null,
    securityPreferences: SecurityPreferences? = null,
    onNewNoteSelected: (() -> Unit)? = null,
    onImportCategorySelected: ((VaultCategoryType) -> Unit)? = null,
    vaultDaoOverride: VaultDao? = null,
    storageHealthServiceOverride: StorageHealthService? = null
) {
    EnforceSecureWindowFlag("VaultHomeScreen")
    val context = LocalContext.current
    val resolvedSessionManager = remember(context, sessionManager) {
        sessionManager ?: SessionManager.getInstance(context.applicationContext)
    }
    val resolvedSecurityPreferences = remember(context, securityPreferences) {
        securityPreferences ?: SecurityPreferences(context.applicationContext)
    }
    val resolvedVaultDao = remember(context, vaultDaoOverride) {
        vaultDaoOverride ?: runCatching {
            VaultDatabase.liveVaultDao(context.applicationContext)
        }.getOrNull()
    }
    val resolvedHealthService = remember(context, resolvedVaultDao, storageHealthServiceOverride) {
        storageHealthServiceOverride ?: resolvedVaultDao?.let {
            StorageHealthServiceImpl(context.applicationContext, it)
        }
    }

    var activeItems by remember { mutableStateOf<List<VaultItemEntity>>(emptyList()) }
    var healthMetrics by remember { mutableStateOf<StorageHealthMetrics?>(null) }

    LaunchedEffect(resolvedVaultDao) {
        val dao = resolvedVaultDao ?: return@LaunchedEffect
        runCatching {
            dao.getItemsByStatus(VaultItemStatus.ACTIVE.name)
                .catch { emit(emptyList()) }
                .collectLatest { items ->
                    val hasEmailRows = items.any { it.category == VaultCategoryType.EMAILS.name }
                    activeItems = items.filterNot {
                        VaultLegacyClassifier.isHiddenFromPrimaryVaultViews(it, hasEmailRows)
                    }
                }
        }
    }

    LaunchedEffect(resolvedHealthService, activeItems.size) {
        val service = resolvedHealthService ?: return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) {
            runCatching { service.getStorageHealthMetrics().getOrNull() }.getOrNull()
        }
        if (loaded != null) {
            healthMetrics = loaded
        }
    }

    val favoriteItems = remember(activeItems) {
        activeItems.filter { it.isFavorite }
    }
    val recentItems = remember(activeItems) {
        activeItems
            .sortedByDescending { maxOf(it.lastOpenedAt ?: 0L, it.modifiedAt, it.createdAt) }
            .take(10)
    }
    val categoryCounts = remember(activeItems, favoriteItems, recentItems) {
        val counts = mutableMapOf<VaultCategoryType, Int>()
        activeItems.forEach { entity ->
            val cat = runCatching { VaultCategoryType.valueOf(entity.category) }
                .getOrDefault(VaultCategoryType.CUSTOM)
            counts[cat] = (counts[cat] ?: 0) + 1
        }
        counts[VaultCategoryType.FAVORITES] = favoriteItems.size
        counts[VaultCategoryType.RECENT] = recentItems.size
        counts
    }

    val categories = remember(categoryCounts) { VaultCategoryItem.getAllCategories(categoryCounts) }
    var searchQuery by remember { mutableStateOf("") }
    var showImportPicker by remember { mutableStateOf(false) }

    val filteredCategories = remember(searchQuery, categories) {
        if (searchQuery.isBlank()) categories
        else categories.filter {
            it.title.contains(searchQuery, ignoreCase = true) ||
                it.subtitle.contains(searchQuery, ignoreCase = true)
        }
    }

    if (showImportPicker) {
        val importCategories = remember(categories) {
            categories.filter {
                it.type == VaultCategoryType.IMAGES ||
                    it.type == VaultCategoryType.DOCUMENTS ||
                    it.type == VaultCategoryType.VIDEOS ||
                    it.type == VaultCategoryType.NOTES ||
                    it.type == VaultCategoryType.PASSWORDS ||
                    it.type == VaultCategoryType.EMAILS
            }
        }
        AlertDialog(
            onDismissRequest = { showImportPicker = false },
            title = { Text("Import to Vault", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Choose a vault module to import or create an encrypted item.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    importCategories.forEach { category ->
                        val itemInteractionSource = remember { MutableInteractionSource() }
                        OutlinedCard(
                            onClick = {
                                showImportPicker = false
                                (onImportCategorySelected ?: onCategorySelected)(category.type)
                            },
                            interactionSource = itemInteractionSource,
                            border = BorderStroke(1.dp, SoftDivider),
                            colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface),
                            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .pressPop3D(interactionSource = itemInteractionSource, shape = RoundedCornerShape(12.dp))
                                .testTag("import_picker_${category.type.name.lowercase()}")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = category.icon,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = category.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = category.subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showImportPicker = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    Scaffold(
        modifier = Modifier.refreshVaultSessionOnInteraction(resolvedSessionManager) {
            resolvedSecurityPreferences.sessionTimeoutSeconds
        },
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Lock,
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
                        onClick = onLockVault,
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .testTag("vault_home_lock_button")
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
                .verticalScroll(rememberScrollState())
                .padding(20.dp)
        ) {
            // Storage Summary Card
            val usedBytes = healthMetrics?.totalEncryptedStorageSizeBytes
                ?: activeItems.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            val availableBytes = healthMetrics?.availableDeviceStorageBytes ?: 0L
            val totalDeviceBytes = healthMetrics?.totalDeviceStorageBytes ?: 0L
            val capacityDenom = if (totalDeviceBytes > 0L) totalDeviceBytes else (usedBytes + availableBytes)
            val usageProgress = if (capacityDenom > 0L) {
                (usedBytes.toFloat() / capacityDenom.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            val storageSummaryText = if (healthMetrics != null) {
                if (totalDeviceBytes > 0L) {
                    "${formatBytes(usedBytes)} used • ${formatBytes(availableBytes)} free of ${formatBytes(totalDeviceBytes)}"
                } else {
                    "${formatBytes(usedBytes)} used • ${formatBytes(availableBytes)} free"
                }
            } else {
                "${formatBytes(usedBytes)} used"
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, SoftDivider),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                tonalElevation = 0.dp
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Vault Storage",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.Bold
                                )
                            )
                            Text(
                                text = storageSummaryText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("vault_storage_summary_text")
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Icon(
                                imageVector = Icons.Default.Storage,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .padding(8.dp)
                                    .size(20.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    LinearProgressIndicator(
                        progress = { usageProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.outlineVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Search Bar (Category filter)
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search vault categories...") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = "Search"
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Default.Clear,
                                contentDescription = "Clear search"
                            )
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("vault_search_bar")
            )

            Spacer(modifier = Modifier.height(20.dp))

            // Quick Actions Section
            Text(
                text = "Quick Actions",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground
            )

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                QuickActionButton(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Default.Add,
                    label = "Import",
                    onClick = { showImportPicker = true },
                    testTag = "vault_quick_action_import"
                )
                QuickActionButton(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Default.NoteAdd,
                    label = "New Note",
                    onClick = {
                        if (onNewNoteSelected != null) {
                            onNewNoteSelected()
                        } else {
                            onCategorySelected(VaultCategoryType.NOTES)
                        }
                    },
                    testTag = "vault_quick_action_note"
                )
                QuickActionButton(
                    modifier = Modifier.weight(1f),
                    icon = Icons.Default.Lock,
                    label = "Lock Vault",
                    onClick = onLockVault,
                    testTag = "vault_quick_action_lock"
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Vault Categories Header
            Text(
                text = "Categories",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Category Cards Layout (2-column Grid)
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val chunks = filteredCategories.chunked(2)
                for (chunk in chunks) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        for (category in chunk) {
                            CategoryCard(
                                modifier = Modifier.weight(1f),
                                item = category,
                                onClick = { onCategorySelected(category.type) }
                            )
                        }
                        if (chunk.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            if (favoriteItems.isNotEmpty()) {
                Spacer(modifier = Modifier.height(24.dp))

                Text(
                    text = "Favorites",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.testTag("vault_home_favorites_header")
                )

                Spacer(modifier = Modifier.height(10.dp))

                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.testTag("vault_home_favorites_section")
                ) {
                    favoriteItems.take(10).forEach { entity ->
                        val itemCategory = runCatching { VaultCategoryType.valueOf(entity.category) }
                            .getOrDefault(VaultCategoryType.CUSTOM)
                        VaultSummaryItemRow(
                            entity = entity,
                            category = itemCategory,
                            leadingIcon = Icons.Default.Star,
                            onClick = { onCategorySelected(itemCategory) }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                text = "Recent",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = MaterialTheme.colorScheme.onBackground
            )

            Spacer(modifier = Modifier.height(10.dp))

            if (recentItems.isEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "No items stored in encrypted vault yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.testTag("vault_home_recent_section")
                ) {
                    recentItems.forEach { entity ->
                        val itemCategory = runCatching { VaultCategoryType.valueOf(entity.category) }
                            .getOrDefault(VaultCategoryType.CUSTOM)
                        VaultSummaryItemRow(
                            entity = entity,
                            category = itemCategory,
                            leadingIcon = categoryIconFor(itemCategory),
                            onClick = { onCategorySelected(itemCategory) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VaultSummaryItemRow(
    entity: VaultItemEntity,
    category: VaultCategoryType,
    leadingIcon: ImageVector,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    Card(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, SoftDivider),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
        modifier = Modifier
            .fillMaxWidth()
            .pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(14.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entity.title.ifBlank { entity.displayName },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${category.name.lowercase().replaceFirstChar { it.uppercase() }} • ${formatBytes(entity.sizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun categoryIconFor(category: VaultCategoryType): ImageVector = when (category) {
    VaultCategoryType.IMAGES -> Icons.Default.Image
    VaultCategoryType.VIDEOS -> Icons.Default.Videocam
    VaultCategoryType.DOCUMENTS -> Icons.Default.Description
    VaultCategoryType.PASSWORDS -> Icons.Default.VpnKey
    VaultCategoryType.NOTES -> Icons.Default.StickyNote2
    VaultCategoryType.EMAILS -> Icons.Default.Email
    VaultCategoryType.FAVORITES -> Icons.Default.Star
    VaultCategoryType.RECENT -> Icons.Default.History
    else -> Icons.Default.Folder
}

@Composable
private fun CategoryCard(
    modifier: Modifier = Modifier,
    item: VaultCategoryItem,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    Card(
        onClick = onClick,
        interactionSource = interactionSource,
        modifier = modifier
            .height(120.dp)
            .pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(16.dp))
            .testTag(item.testTag),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, SoftDivider),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val (tintColor, bgTint) = when (item.type) {
                    VaultCategoryType.IMAGES -> com.example.ui.theme.CoralBadge to com.example.ui.theme.PhotoTint
                    VaultCategoryType.VIDEOS -> com.example.ui.theme.OrangeWarning to com.example.ui.theme.VideoTint
                    VaultCategoryType.DOCUMENTS -> com.example.ui.theme.GoldSecurity to com.example.ui.theme.DocumentTint
                    VaultCategoryType.EMAILS -> com.example.ui.theme.LightSaffron to com.example.ui.theme.EmailTint
                    VaultCategoryType.PASSWORDS -> com.example.ui.theme.MaroonBrand to com.example.ui.theme.PasswordTint
                    VaultCategoryType.NOTES -> com.example.ui.theme.GoldSecurity to com.example.ui.theme.NoteTint
                    VaultCategoryType.FAVORITES -> com.example.ui.theme.CoralBadge to com.example.ui.theme.PhotoTint
                    VaultCategoryType.RECENT -> com.example.ui.theme.GoldSecurity to com.example.ui.theme.DocumentTint
                    else -> com.example.ui.theme.GoldSecurity to com.example.ui.theme.CreamSurface
                }
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(bgTint),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = item.title,
                        tint = tintColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                ) {
                    Text(
                        text = item.itemCountText,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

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
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun QuickActionButton(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    testTag: String
) {
    val interactionSource = remember { MutableInteractionSource() }
    OutlinedButton(
        onClick = onClick,
        interactionSource = interactionSource,
        modifier = modifier
            .height(44.dp)
            .pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(12.dp))
            .testTag(testTag),
        shape = RoundedCornerShape(12.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}
