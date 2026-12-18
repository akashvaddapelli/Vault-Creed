package com.example.ui.search

import android.content.Context
import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.security.EnforceSecureWindowFlag
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun UniversalSearchScreen(
    viewModel: UniversalSearchViewModel,
    onBackClicked: () -> Unit,
    onNavigateToItem: (BaseVaultItem) -> Unit,
    onRequireVaultUnlock: () -> Unit = onBackClicked,
    onRequireAppAuth: () -> Unit = onBackClicked
) {
    val isSearchAuthorized by viewModel.isSearchAuthorized.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val filters by viewModel.filters.collectAsState()
    val sortOption by viewModel.sortOption.collectAsState()
    val enableContentSearchNotes by viewModel.enableContentSearchForNotes.collectAsState()
    val recentSearches by viewModel.recentSearches.collectAsState()
    val searchResults by viewModel.searchResults.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()

    var showFiltersPanel by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current

    EnforceSecureWindowFlag("UniversalSearchScreen")

    DisposableEffect(viewModel) {
        onDispose {
            viewModel.onSearchScreenDisposed()
        }
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    viewModel.onAppBackgrounded()
                }
                Lifecycle.Event.ON_START,
                Lifecycle.Event.ON_RESUME -> {
                    if (!viewModel.onAppForegrounded()) {
                        if (!viewModel.hasValidApplicationSession()) {
                            onRequireAppAuth()
                        } else {
                            onRequireVaultUnlock()
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(Unit) {
        if (!viewModel.checkSessionValidity()) {
            if (!viewModel.hasValidApplicationSession()) {
                onRequireAppAuth()
            } else {
                onRequireVaultUnlock()
            }
        }
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Universal Secure Search", fontWeight = FontWeight.Bold) },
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
                        onClick = { showFiltersPanel = !showFiltersPanel },
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .testTag("search_filter_toggle_btn")
                    ) {
                        Icon(
                            imageVector = if (showFiltersPanel) Icons.Default.FilterAltOff else Icons.Default.FilterAlt,
                            contentDescription = "Filters",
                            tint = if (showFiltersPanel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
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
            if (!isSearchAuthorized) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = "Vault authentication required",
                            modifier = Modifier.size(56.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Vault Authentication Required",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Unlock your vault session to search and view protected items.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val unlockInteraction = remember { MutableInteractionSource() }
                        Button(
                            onClick = onRequireVaultUnlock,
                            interactionSource = unlockInteraction,
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp, 0.dp, 0.dp),
                            modifier = Modifier
                                .pressPop3D(interactionSource = unlockInteraction, shape = RoundedCornerShape(14.dp))
                                .testTag("search_unlock_vault_btn")
                        ) {
                            Text("Unlock Vault")
                        }
                    }
                }
                return@Column
            }

            // Search Input Row
            OutlinedTextField(
                value = searchQuery,
                onValueChange = {
                    viewModel.setSearchQuery(it)
                },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(
                            onClick = { viewModel.setSearchQuery("") },
                            modifier = Modifier.pressPop3D(shape = CircleShape)
                        ) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear search")
                        }
                    }
                },
                placeholder = { Text("Search by title, description, tags, notes...") },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag("universal_search_field"),
                shape = RoundedCornerShape(24.dp),
                singleLine = true
            )

            // Dynamic Filters and Sorting Panel
            AnimatedVisibility(visible = showFiltersPanel) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, SoftDivider),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Advanced Filters", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)

                        // Category selection chip row
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val allChipInteraction = remember { MutableInteractionSource() }
                            InputChip(
                                selected = filters.selectedCategory == null,
                                onClick = { viewModel.setFilters(filters.copy(selectedCategory = null)) },
                                label = { Text("All") },
                                interactionSource = allChipInteraction,
                                elevation = InputChipDefaults.inputChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                                modifier = Modifier.pressPop3D(interactionSource = allChipInteraction, shape = RoundedCornerShape(8.dp))
                            )
                            VaultCategoryType.values().forEach { category ->
                                if (
                                    category != VaultCategoryType.CUSTOM &&
                                    category != VaultCategoryType.FAVORITES &&
                                    category != VaultCategoryType.RECENT &&
                                    category != VaultCategoryType.EMAIL_ATTACHMENT
                                ) {
                                    val catInteraction = remember { MutableInteractionSource() }
                                    InputChip(
                                        selected = filters.selectedCategory == category,
                                        onClick = { viewModel.setFilters(filters.copy(selectedCategory = category)) },
                                        label = { Text(category.name.lowercase().capitalize()) },
                                        interactionSource = catInteraction,
                                        elevation = InputChipDefaults.inputChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
                                        modifier = Modifier.pressPop3D(interactionSource = catInteraction, shape = RoundedCornerShape(8.dp))
                                    )
                                }
                            }
                        }

                        // Boolean switch options
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            FilterSwitchChip(
                                selected = filters.isFavoriteOnly,
                                onCheckedChange = { viewModel.setFilters(filters.copy(isFavoriteOnly = it)) },
                                label = "Favorites"
                            )
                            FilterSwitchChip(
                                selected = filters.isPinnedOnly,
                                onCheckedChange = { viewModel.setFilters(filters.copy(isPinnedOnly = it)) },
                                label = "Pinned"
                            )
                            FilterSwitchChip(
                                selected = enableContentSearchNotes,
                                onCheckedChange = { viewModel.setEnableContentSearchForNotes(it) },
                                label = "Decrypt Notes Content"
                            )
                        }

                        // Dynamic Sorting drop-down selector
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Sort by:", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                            var showSortDropdown by remember { mutableStateOf(false) }
                            Box {
                                TextButton(
                                    onClick = { showSortDropdown = true },
                                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                                ) {
                                    Text(sortOption.displayName)
                                    Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                                }
                                DropdownMenu(expanded = showSortDropdown, onDismissRequest = { showSortDropdown = false }) {
                                    GlobalSortOption.values().forEach { option ->
                                        DropdownMenuItem(
                                            text = { Text(option.displayName) },
                                            onClick = {
                                                viewModel.setSortOption(option)
                                                showSortDropdown = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Recent Searches / List Results Area
            if (searchQuery.isBlank() && recentSearches.isNotEmpty()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Recent Searches", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        TextButton(
                            onClick = { viewModel.clearRecentSearches() },
                            modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                        ) {
                            Text("Clear All")
                        }
                    }
                    recentSearches.forEach { search ->
                        val recentInteraction = remember { MutableInteractionSource() }
                        ListItem(
                            headlineContent = { Text(search) },
                            leadingContent = { Icon(Icons.Default.History, contentDescription = null) },
                            modifier = Modifier
                                .pressPop3D(interactionSource = recentInteraction, shape = RoundedCornerShape(12.dp))
                                .clickable(
                                    interactionSource = recentInteraction,
                                    indication = null
                                ) {
                                    viewModel.setSearchQuery(search)
                                }
                        )
                    }
                }
            } else if (isLoading) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else if (searchResults.isEmpty()) {
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Icon(Icons.Default.SearchOff, contentDescription = null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.outline)
                        Spacer(modifier = Modifier.height(16.dp))
                        Text("No matching items found.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.outline)
                        Text("Refine your query or check filters.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                    }
                }
            } else {
                // Grouped Search Results Display
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    searchResults.forEach { (category, itemsList) ->
                        stickyHeader {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = getCategoryIcon(category),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "${category.name} (${itemsList.size})",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        items(itemsList) { item ->
                            SearchResultItemCard(
                                item = item,
                                onClick = {
                                    when (val decision = viewModel.authorizeResultNavigation(item)) {
                                        is SearchNavigationDecision.Authorized -> onNavigateToItem(decision.item)
                                        SearchNavigationDecision.RequiresVaultPin -> onRequireVaultUnlock()
                                        SearchNavigationDecision.RequiresAppAuth -> onRequireAppAuth()
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun FilterSwitchChip(
    selected: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String
) {
    val interactionSource = remember { MutableInteractionSource() }
    FilterChip(
        selected = selected,
        onClick = { onCheckedChange(!selected) },
        interactionSource = interactionSource,
        elevation = FilterChipDefaults.filterChipElevation(elevation = 0.dp, pressedElevation = 0.dp),
        modifier = Modifier.pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(8.dp)),
        label = { Text(label) },
        leadingIcon = if (selected) {
            { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(12.dp)) }
        } else {
            null
        }
    )
}

@Composable
fun SearchResultItemCard(
    item: BaseVaultItem,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    Card(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, SoftDivider),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .pressPop3D(interactionSource = interactionSource, shape = RoundedCornerShape(16.dp))
    ) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            headlineContent = { Text(item.title, fontWeight = FontWeight.Bold) },
            supportingContent = {
                Column {
                    Text(
                        text = "Size: ${item.sizeBytes} Bytes • Modified: ${formatTimestamp(item.modifiedAt)}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (item.tags.isNotEmpty()) {
                        Row(
                            modifier = Modifier.padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            item.tags.forEach { tag ->
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = tag.name,
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            },
            leadingContent = {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = getCategoryIcon(item.category),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (item.isPinned) {
                        Icon(Icons.Default.PushPin, contentDescription = "Pinned", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                    }
                    if (item.isFavorite) {
                        Icon(Icons.Default.Star, contentDescription = "Favorite", tint = com.example.ui.theme.CoralBadge, modifier = Modifier.size(16.dp))
                    }
                }
            }
        )
    }
}

fun getCategoryIcon(category: VaultCategoryType): androidx.compose.ui.graphics.vector.ImageVector {
    return when (category) {
        VaultCategoryType.IMAGES -> Icons.Default.Image
        VaultCategoryType.VIDEOS -> Icons.Default.Videocam
        VaultCategoryType.DOCUMENTS -> Icons.Default.Description
        VaultCategoryType.PASSWORDS -> Icons.Default.VpnKey
        VaultCategoryType.NOTES -> Icons.Default.StickyNote2
        VaultCategoryType.EMAILS -> Icons.Default.Email
        VaultCategoryType.EMAIL_ATTACHMENT -> Icons.Default.AttachFile
        VaultCategoryType.FAVORITES -> Icons.Default.Star
        VaultCategoryType.RECENT -> Icons.Default.History
        VaultCategoryType.CUSTOM -> Icons.Default.Lock
        else -> Icons.Default.Lock
    }
}

fun formatTimestamp(timestamp: Long): String {
    if (timestamp == 0L) return "Never"
    val sdf = SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault())
    return sdf.format(Date(timestamp))
}
