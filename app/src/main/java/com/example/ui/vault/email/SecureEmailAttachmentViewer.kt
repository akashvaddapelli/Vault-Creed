package com.example.ui.vault.email

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.example.data.SecurityPreferences
import com.example.data.vault.email.model.EmailAttachment
import com.example.security.EnforceSecureWindowFlag
import com.example.security.SessionManager
import com.example.security.refreshVaultSessionOnInteraction
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import java.util.Locale

const val MAX_PREVIEW_TEXT_BYTES = 512 * 1024 // 512 KiB

enum class SupportedAttachmentFormat {
    TEXT,
    IMAGE,
    UNSUPPORTED
}

fun determineAttachmentFormat(attachment: EmailAttachment): SupportedAttachmentFormat {
    val mime = attachment.mimeType.trim().lowercase(Locale.ROOT)
    val ext = attachment.filename.substringAfterLast('.', "").lowercase(Locale.ROOT)

    // Explicit exclusions for types that usually require disk rendering, external apps, or media frameworks
    if (ext in listOf("pdf", "apk", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "zip", "rar", "7z", "tar", "gz", "mp4", "mkv", "avi", "mov", "mp3", "wav", "flac") ||
        mime in listOf("application/pdf", "application/vnd.android.package-archive", "application/zip", "application/x-tar", "application/gzip") ||
        mime.startsWith("video/") || mime.startsWith("audio/") || mime.startsWith("application/vnd.openxmlformats") || mime.startsWith("application/msword")
    ) {
        return SupportedAttachmentFormat.UNSUPPORTED
    }

    if (mime.startsWith("image/") || ext in listOf("jpg", "jpeg", "png", "webp", "gif", "bmp")) {
        return SupportedAttachmentFormat.IMAGE
    }

    if (mime.startsWith("text/") ||
        mime in listOf("application/json", "application/xml", "application/javascript", "application/x-yaml", "text/csv") ||
        ext in listOf("txt", "log", "csv", "json", "xml", "html", "htm", "md", "yaml", "yml", "conf", "ini", "properties", "js", "ts", "kt", "java", "py", "sh", "sql")
    ) {
        return SupportedAttachmentFormat.TEXT
    }

    return SupportedAttachmentFormat.UNSUPPORTED
}

sealed interface AttachmentViewerState {
    val attachment: EmailAttachment

    data class Loading(override val attachment: EmailAttachment) : AttachmentViewerState
    data class TextPreview(
        override val attachment: EmailAttachment,
        val textContent: String,
        val isTruncated: Boolean = false
    ) : AttachmentViewerState
    data class ImagePreview(
        override val attachment: EmailAttachment,
        val bitmap: Bitmap
    ) : AttachmentViewerState
    data class UnsupportedFormat(
        override val attachment: EmailAttachment,
        val reason: String
    ) : AttachmentViewerState
    data class Error(
        override val attachment: EmailAttachment,
        val message: String
    ) : AttachmentViewerState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SecureEmailAttachmentViewer(
    state: AttachmentViewerState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sessionManager = remember(context) { SessionManager.getInstance(context.applicationContext) }
    val securityPreferences = remember(context) { SecurityPreferences(context.applicationContext) }

    EnforceSecureWindowFlag("SecureEmailAttachmentViewer")

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            securePolicy = SecureFlagPolicy.SecureOn
        )
    ) {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .refreshVaultSessionOnInteraction(sessionManager) {
                    securityPreferences.sessionTimeoutSeconds
                }
                .testTag("secure_attachment_viewer_dialog"),
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = state.attachment.filename,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${state.attachment.mimeType} • ${state.attachment.sizeBytes} bytes",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .testTag("attachment_viewer_close_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close Viewer")
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .testTag("attachment_viewer_dismiss_button")
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Close")
                        }
                    }
                )
            }
        ) { innerPadding ->
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                when (state) {
                    is AttachmentViewerState.Loading -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("attachment_viewer_loading"),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator()
                                Spacer(modifier = Modifier.height(16.dp))
                                Text(
                                    text = "Decrypting attachment in memory...",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    }
                    is AttachmentViewerState.TextPreview -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp)
                        ) {
                            if (state.isTruncated) {
                                Surface(
                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, SoftDivider),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 8.dp)
                                ) {
                                    Text(
                                        text = "Preview truncated: showing first 512 KB of text content for memory safety.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier.padding(8.dp)
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, SoftDivider),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                SelectionContainer {
                                    Text(
                                        text = state.textContent,
                                        fontFamily = FontFamily.Monospace,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(12.dp)
                                            .verticalScroll(rememberScrollState())
                                            .testTag("attachment_viewer_text_content")
                                    )
                                }
                            }
                        }
                    }
                    is AttachmentViewerState.ImagePreview -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                bitmap = state.bitmap.asImageBitmap(),
                                contentDescription = state.attachment.filename,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("attachment_viewer_image_content")
                            )
                        }
                    }
                    is AttachmentViewerState.UnsupportedFormat -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surface
                                ),
                                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                                border = BorderStroke(1.dp, SoftDivider),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("attachment_viewer_unsupported")
                            ) {
                                Column(
                                    modifier = Modifier.padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Info,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(48.dp)
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        text = "In-Memory Preview Restricted",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = state.reason,
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.height(12.dp))
                                    Text(
                                        text = "Formats requiring temporary disk storage (such as PDF, APK, Office, audio, and video) are restricted to prevent plaintext file leakage.",
                                        style = MaterialTheme.typography.bodySmall,
                                        textAlign = TextAlign.Center,
                                        color = MaterialTheme.colorScheme.outline
                                    )
                                }
                            }
                        }
                    }
                    is AttachmentViewerState.Error -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Card(
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer
                                ),
                                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.3f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("attachment_viewer_error")
                            ) {
                                Column(
                                    modifier = Modifier.padding(24.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Warning,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(48.dp)
                                    )
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Text(
                                        text = "Attachment Unavailable",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = state.message,
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
