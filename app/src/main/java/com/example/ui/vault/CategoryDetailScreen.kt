package com.example.ui.vault

import androidx.compose.foundation.background
import com.example.data.SecurityPreferences
import com.example.data.model.VaultCategoryType
import com.example.security.EnforceSecureWindowFlag
import com.example.security.SessionManager
import com.example.security.refreshVaultSessionOnInteraction
import com.example.ui.vault.document.DocumentPreviewTempManager
import com.example.ui.vault.image.ImageGalleryScreen
import com.example.ui.vault.image.ImageGalleryViewModel
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoryDetailScreen(
    categoryType: VaultCategoryType,
    onBackClicked: () -> Unit,
    onAuthRequired: () -> Unit = onBackClicked,
    sessionManagerOverride: SessionManager? = null,
    securityPreferencesOverride: SecurityPreferences? = null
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
                    onBackClicked = onBackClicked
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
            else -> {
                val categoryItem = remember(categoryType) {
                    VaultCategoryItem.getAllCategories().firstOrNull { it.type == categoryType }
                        ?: VaultCategoryItem.getAllCategories().first()
                }

                val snackbarHostState = remember { SnackbarHostState() }
                var uploadNotice by remember { mutableStateOf<String?>(null) }

                LaunchedEffect(uploadNotice) {
                    uploadNotice?.let {
                        snackbarHostState.showSnackbar(it)
                        uploadNotice = null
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
                                    modifier = Modifier.testTag("category_detail_back_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ArrowBack,
                                        contentDescription = "Back to Vault Home"
                                    )
                                }
                            }
                        )
                    },
                    floatingActionButton = {
                        FloatingActionButton(
                            onClick = {
                                uploadNotice = "${categoryItem.title} import feature is in placeholder mode."
                            },
                            modifier = Modifier.testTag("category_add_fab"),
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Add ${categoryItem.title}"
                            )
                        }
                    },
                    snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
                ) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(top = 24.dp)
                        ) {
                            // Empty State Illustration Icon Container
                            Box(
                                modifier = Modifier
                                    .size(96.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = categoryItem.icon,
                                    contentDescription = categoryItem.title,
                                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f),
                                    modifier = Modifier.size(48.dp)
                                )
                            }

                            Spacer(modifier = Modifier.height(20.dp))

                            Text(
                                text = "No ${categoryItem.title} Stored",
                                style = MaterialTheme.typography.headlineSmall.copy(
                                    fontWeight = FontWeight.Bold
                                ),
                                color = MaterialTheme.colorScheme.onBackground
                            )

                            Spacer(modifier = Modifier.height(8.dp))

                            Text(
                                text = "Your encrypted ${categoryItem.title.lowercase()} container is currently empty.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )

                            Spacer(modifier = Modifier.height(28.dp))

                            // Future Upload Placeholder Banner
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f),
                                border = androidx.compose.foundation.BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)
                                )
                            ) {
                                Row(
                                    modifier = Modifier.padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.UploadFile,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(28.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column {
                                        Text(
                                            text = "Future Upload Pipeline Placeholder",
                                            style = MaterialTheme.typography.labelLarge.copy(
                                                fontWeight = FontWeight.Bold
                                            ),
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = "Files added here will be protected using AES-256 hardware-backed encryption.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                                        )
                                    }
                                }
                            }
                        }

                        // Bottom Info Label
                        Text(
                            text = "Level 2 Protected Vault Container • Requires PIN for Access",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    }
                }
            }
        }
    }
}
