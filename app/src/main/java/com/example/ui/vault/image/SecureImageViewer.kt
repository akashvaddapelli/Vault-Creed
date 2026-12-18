package com.example.ui.vault.image

import android.graphics.Bitmap
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.example.data.SecurityPreferences
import com.example.data.model.VaultItemPayload
import com.example.data.storage.model.IntegrityVerificationState
import com.example.security.EnforceSecureWindowFlag
import com.example.security.SessionManager
import com.example.security.refreshVaultSessionOnInteraction
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SecureImageViewer(
    item: VaultItemPayload.Image,
    decryptedBitmap: Bitmap?,
    isLoading: Boolean,
    errorMessage: String?,
    integrityCheckState: Pair<String, IntegrityVerificationState?>? = null,
    onVerifyIntegrity: (String) -> Unit = {},
    onClose: () -> Unit,
    onNavigateNext: () -> Unit,
    onNavigatePrevious: () -> Unit
) {
    var showInfoSheet by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    val sessionManager = remember(context) { SessionManager.getInstance(context.applicationContext) }
    val securityPreferences = remember(context) { SecurityPreferences(context.applicationContext) }

    // Token-tracked FLAG_SECURE enforcement: prevents closing the viewer from clearing the host screen's flag.
    EnforceSecureWindowFlag("SecureImageViewer")

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .refreshVaultSessionOnInteraction(sessionManager) {
                    securityPreferences.sessionTimeoutSeconds
                }
                .testTag("secure_image_viewer_container")
        ) {
            // Content Area with Hero Scale/Fade Transition
            AnimatedContent(
                targetState = item,
                transitionSpec = {
                    (fadeIn(animationSpec = tween(250)) + scaleIn(initialScale = 0.94f, animationSpec = tween(250)))
                        .togetherWith(fadeOut(animationSpec = tween(250)) + scaleOut(targetScale = 1.06f, animationSpec = tween(250)))
                },
                label = "hero_viewer_transition"
            ) { targetItem ->
                var scale by remember { mutableStateOf(1f) }
                var offsetX by remember { mutableStateOf(0f) }
                var offsetY by remember { mutableStateOf(0f) }

                when {
                    isLoading -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(
                                    color = Color.White,
                                    modifier = Modifier.testTag("viewer_loading_indicator")
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    text = "Decrypting image payload securely...",
                                    color = Color.White.copy(alpha = 0.8f),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    }
                    errorMessage != null -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                modifier = Modifier.padding(32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ErrorOutline,
                                    contentDescription = "Error",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(48.dp)
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = errorMessage,
                                    color = Color.White,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Spacer(modifier = Modifier.height(20.dp))
                                Button(
                                    onClick = onClose,
                                    shape = RoundedCornerShape(14.dp),
                                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                    modifier = Modifier.pressPop3D(shape = RoundedCornerShape(14.dp))
                                ) {
                                    Text("Close Viewer")
                                }
                            }
                        }
                    }
                    decryptedBitmap != null -> {
                        val imageBitmap = remember(decryptedBitmap) { decryptedBitmap.asImageBitmap() }

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(targetItem.metadata.id) {
                                    detectTapGestures(
                                        onTap = {
                                            showControls = !showControls
                                        },
                                        onDoubleTap = {
                                            if (scale > 1f) {
                                                scale = 1f
                                                offsetX = 0f
                                                offsetY = 0f
                                            } else {
                                                scale = 2.5f
                                            }
                                        }
                                    )
                                }
                                .pointerInput(targetItem.metadata.id) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        scale = (scale * zoom).coerceIn(1f, 5f)
                                        if (scale > 1f) {
                                            offsetX += pan.x
                                            offsetY += pan.y
                                        } else {
                                            offsetX = 0f
                                            offsetY = 0f
                                        }
                                    }
                                }
                                .pointerInput(targetItem.metadata.id) {
                                    var totalDrag = 0f
                                    detectHorizontalDragGestures(
                                        onHorizontalDrag = { change, dragAmount ->
                                            if (scale <= 1f) {
                                                change.consume()
                                                totalDrag += dragAmount
                                            }
                                        },
                                        onDragEnd = {
                                            if (scale <= 1f) {
                                                if (totalDrag < -100f) {
                                                    onNavigateNext()
                                                } else if (totalDrag > 100f) {
                                                    onNavigatePrevious()
                                                }
                                            }
                                            totalDrag = 0f
                                        }
                                    )
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                bitmap = imageBitmap,
                                contentDescription = targetItem.metadata.displayName,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer(
                                        scaleX = scale,
                                        scaleY = scale,
                                        translationX = offsetX,
                                        translationY = offsetY
                                    )
                            )
                        }
                    }
                }
            }

            // Top Bar Overlay with Smooth Fade Animation
            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn(animationSpec = tween(200)),
                exit = fadeOut(animationSpec = tween(200)),
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.5f))
                            .testTag("viewer_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close Viewer",
                            tint = Color.White
                        )
                    }

                    Text(
                        text = item.metadata.displayName,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 16.dp)
                    )

                    IconButton(
                        onClick = { showInfoSheet = true },
                        modifier = Modifier
                            .pressPop3D(shape = CircleShape)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.5f))
                            .testTag("viewer_info_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = "Image Details",
                            tint = Color.White
                        )
                    }
                }
            }

            // Bottom Navigation Hints with Smooth Fade Animation
            if (decryptedBitmap != null) {
                AnimatedVisibility(
                    visible = showControls,
                    enter = fadeIn(animationSpec = tween(200)),
                    exit = fadeOut(animationSpec = tween(200)),
                    modifier = Modifier.align(Alignment.BottomCenter)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(bottom = 24.dp, start = 24.dp, end = 24.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onNavigatePrevious,
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.5f))
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChevronLeft,
                                contentDescription = "Previous Image",
                                tint = Color.White
                            )
                        }

                        Text(
                            text = "Tap to hide controls • Swipe/Arrows to navigate",
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.labelSmall
                        )

                        IconButton(
                            onClick = onNavigateNext,
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.5f))
                        ) {
                            Icon(
                                imageVector = Icons.Default.ChevronRight,
                                contentDescription = "Next Image",
                                tint = Color.White
                            )
                        }
                    }
                }
            }
        }
    }

    // Extended Image Details Modal Bottom Sheet
    if (showInfoSheet) {
        var copyNotificationMessage by remember { mutableStateOf<String?>(null) }

        ModalBottomSheet(
            onDismissRequest = { showInfoSheet = false },
            containerColor = MaterialTheme.colorScheme.background,
            tonalElevation = 0.dp,
            properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Security,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "Encrypted Asset Properties",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                val formattedDate = remember(item.metadata.createdAt) {
                    val sdf = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault())
                    sdf.format(Date(item.metadata.createdAt))
                }

                val formattedSize = remember(item.metadata.sizeBytes) {
                    val kb = item.metadata.sizeBytes / 1024.0
                    val mb = kb / 1024.0
                    if (mb >= 1.0) String.format(Locale.US, "%.2f MB", mb)
                    else String.format(Locale.US, "%.1f KB", kb)
                }

                val checksumString = item.metadata.checksum ?: "N/A"
                val hdrStatus = when (item.isHdr) {
                    true -> "Yes"
                    false -> "No"
                    null -> "Unknown"
                }

                InfoRow("Display Name", item.metadata.displayName)
                InfoRow("Resolution", "${item.width} x ${item.height} px")
                InfoRow("HDR", hdrStatus)
                InfoRow("File Size", formattedSize)
                InfoRow("Imported On", formattedDate)
                InfoRow("Category", item.metadata.category.name)
                InfoRow("Security Profile", "AES-256-GCM (Version ${item.metadata.securityProfileVersion})")
                InfoRow("SHA-256 Checksum", if (checksumString.length > 20) checksumString.take(20) + "..." else checksumString)

                Spacer(modifier = Modifier.height(16.dp))

                // Copy Buttons Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            clipboardManager.setText(AnnotatedString(checksumString))
                            copyNotificationMessage = "SHA-256 Checksum copied to clipboard!"
                        },
                        modifier = Modifier
                            .weight(1f)
                            .pressPop3D(shape = RoundedCornerShape(12.dp)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(imageVector = Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Copy Hash")
                    }

                    OutlinedButton(
                        onClick = {
                            val fullMetadata = """
                                Name: ${item.metadata.displayName}
                                Resolution: ${item.width} x ${item.height} px
                                HDR: $hdrStatus
                                Size: $formattedSize
                                Imported: $formattedDate
                                Security Profile: AES-256-GCM (v${item.metadata.securityProfileVersion})
                                Checksum: $checksumString
                            """.trimIndent()
                            clipboardManager.setText(AnnotatedString(fullMetadata))
                            copyNotificationMessage = "Asset metadata copied to clipboard!"
                        },
                        modifier = Modifier
                            .weight(1f)
                            .pressPop3D(shape = RoundedCornerShape(12.dp)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(imageVector = Icons.Default.CopyAll, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Copy Meta")
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Integrity Verification Action & Status
                Button(
                    onClick = { onVerifyIntegrity(item.metadata.id) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .pressPop3D(shape = RoundedCornerShape(12.dp)),
                    shape = RoundedCornerShape(12.dp),
                    elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                ) {
                    Icon(imageVector = Icons.Default.Verified, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Verify Payload Integrity (SHA-256)")
                }

                // Integrity Verification Status Banner
                if (integrityCheckState?.first == item.metadata.id) {
                    Spacer(modifier = Modifier.height(12.dp))
                    val state = integrityCheckState.second
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, SoftDivider),
                        color = when (state) {
                            null -> MaterialTheme.colorScheme.surfaceVariant
                            IntegrityVerificationState.VERIFIED -> MaterialTheme.colorScheme.primaryContainer
                            IntegrityVerificationState.CORRUPTED -> MaterialTheme.colorScheme.errorContainer
                            IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED -> MaterialTheme.colorScheme.errorContainer
                            IntegrityVerificationState.UNVERIFIABLE -> MaterialTheme.colorScheme.surfaceVariant
                            IntegrityVerificationState.VERIFICATION_FAILED -> MaterialTheme.colorScheme.errorContainer
                            IntegrityVerificationState.FILE_UNAVAILABLE -> MaterialTheme.colorScheme.errorContainer
                        },
                        modifier = Modifier.fillMaxWidth().testTag("integrity_status_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            when (state) {
                                null -> {
                                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = "Verifying payload integrity against SHA-256 checksum...",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                IntegrityVerificationState.VERIFIED -> {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = "Integrity Verified",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = "Integrity Verified: SHA-256 checksum matches vault record.",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                                IntegrityVerificationState.CORRUPTED -> {
                                    Icon(
                                        imageVector = Icons.Default.Warning,
                                        contentDescription = "Integrity Violation",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = "Integrity Violation: Payload hash mismatch detected and file quarantined.",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                                IntegrityVerificationState.CORRUPTED_QUARANTINE_FAILED -> {
                                    Icon(
                                        imageVector = Icons.Default.Warning,
                                        contentDescription = "Integrity Violation Quarantine Failed",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = "Integrity Violation: Payload hash mismatch detected, but quarantine failed (file was not moved).",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                                IntegrityVerificationState.UNVERIFIABLE -> {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = "Integrity Unverifiable",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = "Integrity Unverifiable: Missing or invalid checksum metadata.",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IntegrityVerificationState.VERIFICATION_FAILED -> {
                                    Icon(
                                        imageVector = Icons.Default.ErrorOutline,
                                        contentDescription = "Verification Failed",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = "Verification Failed: Unable to decrypt or read payload.",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                                IntegrityVerificationState.FILE_UNAVAILABLE -> {
                                    Icon(
                                        imageVector = Icons.Default.ErrorOutline,
                                        contentDescription = "File Unavailable",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = "File Unavailable: Encrypted payload file was not found.",
                                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                    }
                }

                copyNotificationMessage?.let { msg ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, SoftDivider),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Internal storage paths are strictly masked for zero-disk trace security. Metadata is read-only.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
