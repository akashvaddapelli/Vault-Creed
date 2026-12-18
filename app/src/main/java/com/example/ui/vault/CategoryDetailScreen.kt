package com.example.ui.vault

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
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
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.SecurityPreferences
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.db.VaultLegacyClassifier
import com.example.security.EnforceSecureWindowFlag
import com.example.security.SessionManager
import com.example.security.refreshVaultSessionOnInteraction
import com.example.ui.health.formatBytes
import com.example.ui.vault.document.DocumentPreviewTempManager
import com.example.ui.vault.image.ImageGalleryScreen
import com.example.ui.vault.image.ImageGalleryViewModel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoryDetailScreen(
    categoryType: VaultCategoryType,
    onBackClicked: () -> Unit,
    onAuthRequired: () -> Unit = onBackClicked,
    sessionManagerOverride: SessionManager? = null,
    securityPreferencesOverride: SecurityPreferences? = null,
    onNavigateToCategory: (VaultCategoryType) -> Unit = {},
    startNewNote: Boolean = false,
    onConsumedStartNewNote: () -> Unit = {},
    vaultDaoOverride: VaultDao? = null
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    EnforceSecureWindowFlag("CategoryDetailScreen")
    val sessionManager = remember(context, sessionManagerOverride) {
        sessionManagerOverride ?: SessionManager.getInstance(context.applicationContext)
    }
    val securityPreferences = remember(context, securityPreferencesOverride) {
        securityPreferencesOverride ?: SecurityPreferences(context.applicationContext)
    }
    val isAppActive by sessionManager.isApplicationSessionActive.collectAsStateWithLifecycle()
    val isVaultActive by sessionManager.isVaultSessionActive.collectAsStateWithLifecycle()
    var lifecycleValidationTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner, sessionManager, securityPreferences) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START,
                Lifecycle.Event.ON_RESUME -> {
                    sessionManager.validateSessionOnForeground(
                        autoLockTimeoutSeconds = securityPreferences.autoLockTimeoutSeconds,
                        sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds
                    )
                    lifecycleValidationTick++
                }
                Lifecycle.Event.ON_STOP -> {
                    DocumentPreviewTempManager.purgeAllPreviewTempFiles(context.applicationContext)
                    sessionManager.recordAppBackgrounded()
                    lifecycleValidationTick++
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Read observed states and tick so Compose re-evaluates dynamically on any session/lifecycle update.
    @Suppress("UNUSED_EXPRESSION")
    isAppActive
    @Suppress("UNUSED_EXPRESSION")
    isVaultActive
    @Suppress("UNUSED_EXPRESSION")
    lifecycleValidationTick

    val isAuthorized = sessionManager.hasValidVaultSession(securityPreferences.sessionTimeoutSeconds)

    LaunchedEffect(isAuthorized, lifecycleValidationTick) {
        if (!isAuthorized) {
            DocumentPreviewTempManager.purgeAllPreviewTempFiles(context.applicationContext)
            onAuthRequired()
        }
    }

    if (!isAuthorized) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .refreshVaultSessionOnInteraction(sessionManager) {
                securityPreferences.sessionTimeoutSeconds
            }
    ) {
        when (categoryType) {
            VaultCategoryType.IMAGES -> {
                val imageGalleryViewModel: ImageGalleryViewModel = viewModel(
                    factory = ImageGalleryViewModel.Factory(context.applicationContext)
                )
                ImageGalleryScreen(
                    viewModel = imageGalleryViewModel,
                    onBackClicked = onBackClicked
                )
            }
            VaultCategoryType.NOTES -> {
                val notesVaultViewModel: com.example.ui.vault.note.NotesVaultViewModel = viewModel(
                    factory = com.example.ui.vault.note.NotesVaultViewModel.Factory(context.applicationContext)
                )
                com.example.ui.vault.note.NotesVaultScreen(
                    viewModel = notesVaultViewModel,
                    onBackClicked = onBackClicked,
                    startWithNewNote = startNewNote,
                    onConsumedStartWithNewNote = onConsumedStartNewNote
                )
            }
            VaultCategoryType.EMAILS -> {
                val emailVaultViewModel: com.example.ui.vault.email.EmailVaultViewModel = viewModel(
                    factory = com.example.ui.vault.email.EmailVaultViewModel.Factory(context.applicationContext)
                )
                com.example.ui.vault.email.EmailVaultScreen(
                    viewModel = emailVaultViewModel,
                    onBackClicked = onBackClicked
                )
            }
            VaultCategoryType.PASSWORDS -> {
                val passwordVaultViewModel: com.example.ui.vault.password.PasswordVaultViewModel = viewModel(
                    factory = com.example.ui.vault.password.PasswordVaultViewModel.Factory(context.applicationContext)
                )
                com.example.ui.vault.password.PasswordVaultScreen(
                    viewModel = passwordVaultViewModel,
                    onBackClicked = onBackClicked
                )
            }
            VaultCategoryType.DOCUMENTS -> {
                val documentVaultViewModel: com.example.ui.vault.document.DocumentVaultViewModel = viewModel(
                    factory = com.example.ui.vault.document.DocumentVaultViewModel.Factory(context.applicationContext)
                )
                com.example.ui.vault.document.DocumentVaultScreen(
                    viewModel = documentVaultViewModel,
                    onBackClicked = onBackClicked
                )
            }
            VaultCategoryType.VIDEOS -> {
                val videoVaultViewModel: com.example.ui.vault.video.VideoVaultViewModel = viewModel(
                    factory = com.example.ui.vault.video.VideoVaultViewModel.Factory(context.applicationContext)
                )
                com.example.ui.vault.video.VideoVaultScreen(
                    viewModel = videoVaultViewModel,
                    onBackClicked = onBackClicked
                )
            }
            VaultCategoryType.FAVORITES,
            VaultCategoryType.RECENT -> {
                val categoryItem = remember(categoryType) {
                    VaultCategoryItem.getAllCategories().firstOrNull { it.type == categoryType }
                        ?: VaultCategoryItem.getAllCategories().first()
                }
                val resolvedVaultDao = remember(context, vaultDaoOverride) {
                    vaultDaoOverride ?: runCatching {
                        VaultDatabase.liveVaultDao(context.applicationContext)
                    }.getOrNull()
                }
                var activeItems by remember { mutableStateOf<List<VaultItemEntity>>(emptyList()) }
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
                val matchingItems = remember(activeItems, categoryType) {
                    if (categoryType == VaultCategoryType.FAVORITES) {
                        activeItems.filter { it.isFavorite }
                    } else {
                        activeItems
                            .sortedByDescending { maxOf(it.lastOpenedAt ?: 0L, it.modifiedAt, it.createdAt) }
                            .take(10)
                    }
                }

                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = categoryItem.icon,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = categoryItem.title,
                                        style = MaterialTheme.typography.titleLarge.copy(
                                            fontWeight = FontWeight.Bold
                                        )
                                    )
                                }
                            },
                            navigationIcon = {
                                IconButton(
                                    onClick = onBackClicked,
                                    modifier = Modifier
                                        .pressPop3D(shape = CircleShape)
                                        .testTag("category_detail_back_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Back to Vault Home"
                                    )
                                }
                            }
                        )
                    }
                ) { innerPadding ->
                    if (matchingItems.isEmpty()) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(88.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = categoryItem.icon,
                                    contentDescription = categoryItem.title,
                                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
                                    modifier = Modifier.size(44.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                text = if (categoryType == VaultCategoryType.FAVORITES) {
                                    "No Favorite Items Yet"
                                } else {
                                    "No Recent Items Yet"
                                },
                                style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = if (categoryType == VaultCategoryType.FAVORITES) {
                                    "Star items inside any vault category to see them here."
                                } else {
                                    "Items you add or open in your vault will appear here."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(matchingItems, key = { it.id }) { entity ->
                                val itemCategory = runCatching { VaultCategoryType.valueOf(entity.category) }
                                    .getOrDefault(VaultCategoryType.CUSTOM)
                                val itemInteractionSource = remember { MutableInteractionSource() }
                                Card(
                                    onClick = { onNavigateToCategory(itemCategory) },
                                    interactionSource = itemInteractionSource,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, SoftDivider),
                                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .pressPop3D(interactionSource = itemInteractionSource, shape = RoundedCornerShape(14.dp))
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = if (categoryType == VaultCategoryType.FAVORITES) {
                                                Icons.Default.Star
                                            } else {
                                                Icons.Default.History
                                            },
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
                                                text = "${itemCategory.name.lowercase().replaceFirstChar { it.uppercase() }} • ${formatBytes(entity.sizeBytes)}",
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
                        }
                    }
                }
            }
            else -> {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    text = categoryType.name.lowercase().replaceFirstChar { it.uppercase() },
                                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                                )
                            },
                            navigationIcon = {
                                IconButton(
                                    onClick = onBackClicked,
                                    modifier = Modifier.testTag("category_detail_back_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Back to Vault Home"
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
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = "Use the Images, Videos, Documents, Passwords, Notes, or Emails modules to manage encrypted items.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }
}
