package com.example.ui.vault.video

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.example.data.model.VaultItemPayload
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.StorageService
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.security.EnforceSecureWindowFlag
import com.example.security.SessionManager
import com.example.ui.theme.pressPop3D
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(UnstableApi::class)
enum class VideoScaleMode(val label: String, val mode: Int) {
    FIT("Fit", AspectRatioFrameLayout.RESIZE_MODE_FIT),
    ZOOM("Zoom", AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
    FILL("Fill", AspectRatioFrameLayout.RESIZE_MODE_FILL),
    RATIO_16_9("16:9", AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH),
    RATIO_4_3("4:3", AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT)
}

/**
 * Material 3 Secure Video Player with Media3 ExoPlayer Integration.
 *
 * Security & Feature Highlights:
 * 1. Enforces [android.view.WindowManager.LayoutParams.FLAG_SECURE] to block screen recording and screenshots.
 * 2. Zero-Disk-Trace streaming via [SecureVaultDataSourceFactory].
 * 3. Play, Pause, Seek (+10s / -10s), Speed (0.5x-2.0x), Mute, Repeat/Loop.
 * 4. Picture Ratio / Aspect Scaling toggle.
 * 5. Current time, remaining time, seek bar slider with auto-resume.
 * 6. Audit event recording for security monitoring.
 */
@OptIn(UnstableApi::class)
@Composable
fun SecureVideoPlayer(
    payload: VaultItemPayload.Video,
    storageService: StorageService,
    encryptionService: EncryptionService,
    auditLogService: AuditLogService? = null,
    sessionManager: SessionManager? = null,
    onClose: () -> Unit,
    onExportRequested: () -> Unit,
    onRegisterPlayerCleanup: ((() -> Unit)?) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    EnforceSecureWindowFlag("SecureVideoPlayer")

    LaunchedEffect(payload.metadata.id) {
        auditLogService?.logEvent(
            eventType = AuditEventType.VIDEO_VIEWED,
            description = "Started secure playback session for video '${payload.metadata.displayName}'",
            severity = AuditLogSeverity.INFO
        )
    }

    // Player States
    var isPlaying by remember { mutableStateOf(false) }
    var currentPositionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(if (payload.durationMs > 0) payload.durationMs else 1L) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var isMuted by remember { mutableStateOf(false) }
    var isLooping by remember { mutableStateOf(false) }
    var scaleMode by remember { mutableStateOf(VideoScaleMode.FIT) }
    var areControlsVisible by remember { mutableStateOf(true) }
    var isSpeedMenuExpanded by remember { mutableStateOf(false) }
    var isScaleMenuExpanded by remember { mutableStateOf(false) }

    val dataSourceFactory = remember(payload.metadata.id, sessionManager) {
        SecureVaultDataSourceFactory(
            itemId = payload.metadata.id,
            storageService = storageService,
            encryptionService = encryptionService,
            sessionManager = sessionManager
        )
    }

    // Initialize ExoPlayer
    val exoPlayer = remember(payload.metadata.id, dataSourceFactory) {
        ExoPlayer.Builder(context).build().apply {
            val mediaSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                .createMediaSource(MediaItem.fromUri(Uri.parse("vault://video/${payload.metadata.id}")))

            setMediaSource(mediaSource)
            prepare()
            playWhenReady = true
        }
    }

    val isPlayerReleased = remember(exoPlayer) { java.util.concurrent.atomic.AtomicBoolean(false) }

    val releasePlayer = remember(exoPlayer, dataSourceFactory) {
        {
            if (isPlayerReleased.compareAndSet(false, true)) {
                dataSourceFactory.releaseAndWipeAll()
                val releaseAction = {
                    runCatching { exoPlayer.stop() }
                    runCatching { exoPlayer.release() }
                    dataSourceFactory.releaseAndWipeAll()
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    releaseAction()
                } else {
                    Handler(Looper.getMainLooper()).post { releaseAction() }
                }
            }
        }
    }

    BackHandler {
        onClose()
    }

    // ExoPlayer Listener
    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                scope.launch {
                    if (playing) {
                        auditLogService?.logEvent(
                            eventType = AuditEventType.VIDEO_PLAY_STARTED,
                            description = "Started playback of '${payload.metadata.displayName}'",
                            severity = AuditLogSeverity.INFO
                        )
                    } else {
                        auditLogService?.logEvent(
                            eventType = AuditEventType.VIDEO_PAUSED,
                            description = "Paused playback of '${payload.metadata.displayName}'",
                            severity = AuditLogSeverity.INFO
                        )
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    if (exoPlayer.duration > 0) durationMs = exoPlayer.duration
                } else if (playbackState == Player.STATE_ENDED) {
                    isPlaying = false
                    scope.launch {
                        auditLogService?.logEvent(
                            eventType = AuditEventType.VIDEO_PLAY_COMPLETED,
                            description = "Completed playback of '${payload.metadata.displayName}'",
                            severity = AuditLogSeverity.INFO
                        )
                    }
                }
            }
        }
        exoPlayer.addListener(listener)
        onRegisterPlayerCleanup(releasePlayer)

        onDispose {
            onRegisterPlayerCleanup(null)
            exoPlayer.removeListener(listener)
            releasePlayer()
        }
    }

    // Periodic Position Progress Updates
    LaunchedEffect(isPlaying) {
        while (isPlaying) {
            currentPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            if (exoPlayer.duration > 0) durationMs = exoPlayer.duration
            delay(250)
        }
    }

    // Controls Auto-Hide
    LaunchedEffect(areControlsVisible, isPlaying) {
        if (areControlsVisible && isPlaying) {
            delay(4000)
            areControlsVisible = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { areControlsVisible = !areControlsVisible }
                )
            }
            .testTag("secure_video_player_container")
    ) {
        // ExoPlayer Surface View
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false // Custom Compose Controls
                    resizeMode = scaleMode.mode
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
            },
            update = { playerView ->
                playerView.resizeMode = scaleMode.mode
            },
            modifier = Modifier.fillMaxSize()
        )

        // Overlay Controls
        AnimatedVisibility(
            visible = areControlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
            ) {
                // Top Action Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        IconButton(
                            onClick = onClose,
                            modifier = Modifier
                                .pressPop3D(shape = CircleShape)
                                .testTag("video_player_back_button")
                        ) {
                            Icon(imageVector = Icons.Default.ArrowBack, contentDescription = "Close Player", tint = Color.White)
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = payload.metadata.displayName,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = Color.White,
                                maxLines = 1
                            )
                            Text(
                                text = "${payload.width}x${payload.height} • ${payload.codecPlaceholder.uppercase()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White.copy(alpha = 0.7f)
                            )
                        }
                    }

                    Row {
                        IconButton(
                            onClick = onExportRequested,
                            modifier = Modifier.pressPop3D(shape = CircleShape)
                        ) {
                            Icon(imageVector = Icons.Default.Download, contentDescription = "Export Video", tint = Color.White)
                        }
                    }
                }

                // Center Playback Controls (Rewind 10s, Play/Pause, Fast Forward 10s)
                Row(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            val newPos = (exoPlayer.currentPosition - 10000).coerceAtLeast(0)
                            exoPlayer.seekTo(newPos)
                            currentPositionMs = newPos
                            scope.launch {
                                auditLogService?.logEvent(
                                    eventType = AuditEventType.VIDEO_SEEKED,
                                    description = "Rewound video 10s to ${formatTimeMs(newPos)}",
                                    severity = AuditLogSeverity.INFO
                                )
                            }
                        },
                        modifier = Modifier
                            .size(52.dp)
                            .pressPop3D(shape = CircleShape)
                            .background(Color.White.copy(alpha = 0.2f), CircleShape)
                            .testTag("video_rewind_10s")
                    ) {
                        Icon(imageVector = Icons.Default.Replay10, contentDescription = "Rewind 10s", tint = Color.White, modifier = Modifier.size(32.dp))
                    }

                    IconButton(
                        onClick = {
                            if (isPlaying) exoPlayer.pause() else exoPlayer.play()
                        },
                        modifier = Modifier
                            .size(68.dp)
                            .pressPop3D(shape = CircleShape)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                            .testTag("video_play_pause_toggle")
                    ) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = Color.White,
                            modifier = Modifier.size(40.dp)
                        )
                    }

                    IconButton(
                        onClick = {
                            val newPos = (exoPlayer.currentPosition + 10000).coerceAtMost(durationMs)
                            exoPlayer.seekTo(newPos)
                            currentPositionMs = newPos
                            scope.launch {
                                auditLogService?.logEvent(
                                    eventType = AuditEventType.VIDEO_SEEKED,
                                    description = "Fast forwarded video 10s to ${formatTimeMs(newPos)}",
                                    severity = AuditLogSeverity.INFO
                                )
                            }
                        },
                        modifier = Modifier
                            .size(52.dp)
                            .pressPop3D(shape = CircleShape)
                            .background(Color.White.copy(alpha = 0.2f), CircleShape)
                            .testTag("video_fast_forward_10s")
                    ) {
                        Icon(imageVector = Icons.Default.Forward10, contentDescription = "Fast Forward 10s", tint = Color.White, modifier = Modifier.size(32.dp))
                    }
                }

                // Bottom Control Bar
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(16.dp)
                ) {
                    // Time Labels & Secondary Option Buttons
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${formatTimeMs(currentPositionMs)} / ${formatTimeMs(durationMs)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White
                        )

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Mute Toggle
                            IconButton(
                                onClick = {
                                    isMuted = !isMuted
                                    exoPlayer.volume = if (isMuted) 0f else 1f
                                },
                                modifier = Modifier.pressPop3D(shape = CircleShape)
                            ) {
                                Icon(
                                    imageVector = if (isMuted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                                    contentDescription = "Mute Toggle",
                                    tint = Color.White
                                )
                            }

                            // Repeat / Loop Toggle
                            IconButton(
                                onClick = {
                                    isLooping = !isLooping
                                    exoPlayer.repeatMode = if (isLooping) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                                },
                                modifier = Modifier.pressPop3D(shape = CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Repeat,
                                    contentDescription = "Loop Toggle",
                                    tint = if (isLooping) MaterialTheme.colorScheme.primary else Color.White
                                )
                            }

                            // Aspect Ratio Scaling Dropdown
                            Box {
                                IconButton(
                                    onClick = { isScaleMenuExpanded = true },
                                    modifier = Modifier.pressPop3D(shape = CircleShape)
                                ) {
                                    Icon(imageVector = Icons.Default.AspectRatio, contentDescription = "Aspect Ratio", tint = Color.White)
                                }
                                DropdownMenu(
                                    expanded = isScaleMenuExpanded,
                                    onDismissRequest = { isScaleMenuExpanded = false }
                                ) {
                                    VideoScaleMode.values().forEach { mode ->
                                        DropdownMenuItem(
                                            text = { Text(mode.label) },
                                            onClick = {
                                                scaleMode = mode
                                                isScaleMenuExpanded = false
                                            },
                                            leadingIcon = {
                                                if (scaleMode == mode) {
                                                    Icon(imageVector = Icons.Default.Check, contentDescription = null)
                                                }
                                            }
                                        )
                                    }
                                }
                            }

                            // Playback Speed Dropdown
                            Box {
                                TextButton(
                                    onClick = { isSpeedMenuExpanded = true },
                                    modifier = Modifier
                                        .pressPop3D(shape = RoundedCornerShape(12.dp))
                                        .testTag("video_speed_button")
                                ) {
                                    Text("${playbackSpeed}x", color = Color.White, fontWeight = FontWeight.Bold)
                                }
                                DropdownMenu(
                                    expanded = isSpeedMenuExpanded,
                                    onDismissRequest = { isSpeedMenuExpanded = false }
                                ) {
                                    listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { speed ->
                                        DropdownMenuItem(
                                            text = { Text("${speed}x") },
                                            onClick = {
                                                playbackSpeed = speed
                                                exoPlayer.playbackParameters = PlaybackParameters(speed)
                                                isSpeedMenuExpanded = false
                                            },
                                            leadingIcon = {
                                                if (playbackSpeed == speed) {
                                                    Icon(imageVector = Icons.Default.Check, contentDescription = null)
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Progress Slider
                    Slider(
                        value = if (durationMs > 0) currentPositionMs.toFloat() / durationMs.toFloat() else 0f,
                        onValueChange = { fraction ->
                            val targetMs = (fraction * durationMs).toLong()
                            currentPositionMs = targetMs
                        },
                        onValueChangeFinished = {
                            exoPlayer.seekTo(currentPositionMs)
                            scope.launch {
                                auditLogService?.logEvent(
                                    eventType = AuditEventType.VIDEO_SEEKED,
                                    description = "Seeked video to ${formatTimeMs(currentPositionMs)}",
                                    severity = AuditLogSeverity.INFO
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("video_progress_slider")
                    )
                }
            }
        }
    }
}

private fun formatTimeMs(timeMs: Long): String {
    if (timeMs <= 0) return "00:00"
    val totalSecs = timeMs / 1000
    val secs = totalSecs % 60
    val mins = (totalSecs / 60) % 60
    val hours = totalSecs / 3600

    return if (hours > 0) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}
