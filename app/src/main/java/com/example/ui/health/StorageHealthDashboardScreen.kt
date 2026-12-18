package com.example.ui.health

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import com.example.data.storage.model.StorageHealthStatus
import com.example.ui.theme.SoftDivider
import com.example.ui.theme.pressPop3D
import java.text.DecimalFormat

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageHealthDashboardScreen(
    viewModel: StorageHealthDashboardViewModel,
    onBackClicked: () -> Unit
) {
    val scrollState = rememberScrollState()

    val healthMetrics by viewModel.healthMetrics.collectAsState()
    val statistics by viewModel.vaultStatistics.collectAsState()
    val diagnosticReport by viewModel.diagnosticReport.collectAsState()
    val isChecking by viewModel.isChecking.collectAsState()
    val isRepairing by viewModel.isRepairing.collectAsState()

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("Storage Health & Diagnostics", fontWeight = FontWeight.Bold) },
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
                        onClick = { viewModel.loadHealthAndStats() },
                        modifier = Modifier.pressPop3D(shape = CircleShape)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh stats")
                    }
                }
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(scrollState)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Part 11: Storage Health Visual Indicator
            healthMetrics?.let { metrics ->
                StorageHealthVisualCard(
                    status = metrics.healthStatus,
                    totalItems = metrics.totalEncryptedItems,
                    totalBytes = metrics.totalEncryptedStorageSizeBytes,
                    freeBytes = metrics.availableDeviceStorageBytes,
                    totalDeviceBytes = metrics.totalDeviceStorageBytes
                )

                Text("Vault & Cache Locations", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Card(
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, SoftDivider),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        DiagnosticMetricRow(
                            label = "Encrypted Payloads (vault/temp)",
                            value = formatBytes(metrics.temporaryStorageUsageBytes)
                        )
                        DiagnosticMetricRow(
                            label = "Encrypted Thumbnails (vault/thumbnails)",
                            value = formatBytes(metrics.thumbnailsStorageSizeBytes)
                        )
                        DiagnosticMetricRow(
                            label = "Thumbnail Temp Cache (thumbnail_temp)",
                            value = formatBytes(metrics.thumbnailTempSizeBytes)
                        )
                        DiagnosticMetricRow(
                            label = "Total Cache & Preview Temp",
                            value = formatBytes(metrics.cacheUsageBytes)
                        )
                        DiagnosticMetricRow(
                            label = "Device Storage (Available / Total)",
                            value = "${formatBytes(metrics.availableDeviceStorageBytes)} / ${formatBytes(metrics.totalDeviceStorageBytes)}"
                        )
                    }
                }
            } ?: Box(
                modifier = Modifier.fillMaxWidth().height(120.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }

            // Category Statistics Breakdown
            Text("Storage Breakdown", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            statistics?.categoryBreakdown?.let { breakdown ->
                Card(
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, SoftDivider),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        breakdown.forEach { (catName, stats) ->
                            if (stats.itemCount > 0 || catName == "TRASH") {
                                CategoryBreakdownRow(
                                    name = catName.lowercase().replaceFirstChar { it.uppercase() },
                                    count = stats.itemCount,
                                    bytes = stats.totalSizeBytes
                                )
                            }
                        }
                    }
                }
            } ?: Text("No category statistics available.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)

            Divider()

            // Part 13: Diagnostics Section
            Text("System Integrity Scanner", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Card(
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, SoftDivider),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (diagnosticReport.orphanedFileCount > 0 || diagnosticReport.missingPayloadCount > 0) {
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.15f)
                    } else {
                        MaterialTheme.colorScheme.surface
                    }
                )
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Diagnostics Diagnostics Report", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodyLarge)
                            Text("Checks synchronicity between database index and filesystem.", style = MaterialTheme.typography.bodySmall)
                        }
                        if (isChecking) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        } else {
                            Icon(
                                imageVector = if (diagnosticReport.orphanedFileCount > 0 || diagnosticReport.missingPayloadCount > 0) {
                                    Icons.Default.Warning
                                } else {
                                    Icons.Default.CheckCircle
                                },
                                contentDescription = null,
                                tint = if (diagnosticReport.orphanedFileCount > 0 || diagnosticReport.missingPayloadCount > 0) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                }
                            )
                        }
                    }

                    Divider(color = MaterialTheme.colorScheme.outlineVariant)

                    DiagnosticMetricRow(
                        label = "Orphaned Files (Unindexed Payload on Disk)",
                        value = "${diagnosticReport.orphanedFileCount} files"
                    )

                    DiagnosticMetricRow(
                        label = "Missing Payloads (Dead Database Indexes)",
                        value = "${diagnosticReport.missingPayloadCount} records"
                    )

                    if (diagnosticReport.orphanedFileCount > 0 || diagnosticReport.missingPayloadCount > 0) {
                        Button(
                            onClick = { viewModel.repairVault() },
                            enabled = !isRepairing,
                            elevation = ButtonDefaults.buttonElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .pressPop3D(shape = RoundedCornerShape(12.dp))
                                .testTag("diagnostics_repair_btn")
                        ) {
                            if (isRepairing) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), color = MaterialTheme.colorScheme.onError)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Repairing and calibrating...")
                            } else {
                                Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Repair and Clean Vault indexes")
                            }
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Verified, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                                Text("All metadata records perfectly synchronized with hardware disk files.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                        }
                    }
                }
            }

            Divider()

            // Part 14: About Section (Cryptographic Disclosure)
            Text("Cryptographic Security Specifications", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Card(
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, SoftDivider),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp, pressedElevation = 0.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DisclosureRow(label = "Application Version", value = "v1.0.4-LTS (Kotlin 1.9 & Compose)")
                    DisclosureRow(label = "Master Key Stretching", value = "PBKDF2-HMAC-SHA256 (NIST-Compliant)")
                    DisclosureRow(label = "PBKDF2 Iteration Count", value = "100,000 Key stretching loops")
                    DisclosureRow(label = "Symmetric Encryption", value = "AES-256-GCM Hardware-Accelerated")
                    DisclosureRow(label = "Initialization Vector (IV)", value = "12-Byte (96-Bit) random salt block")
                    DisclosureRow(label = "Authentication Tag Size", value = "16-Byte (128-Bit) integrity signature")
                    DisclosureRow(label = "Android Keystore Backing", value = "StrongBox / Hardware Tee-backed AES")
                    DisclosureRow(label = "Zero-Disk Decryption", value = "Strictly Ephemeral in-memory payloads only")
                }
            }
        }
    }
}

@Composable
fun StorageHealthVisualCard(
    status: StorageHealthStatus,
    totalItems: Int,
    totalBytes: Long,
    freeBytes: Long,
    totalDeviceBytes: Long = 0L
) {
    val statusColor = when (status) {
        StorageHealthStatus.EXCELLENT -> Color(0xFF4CAF50)
        StorageHealthStatus.HEALTHY -> Color(0xFF2196F3)
        StorageHealthStatus.WARNING -> Color(0xFFFF9800)
        StorageHealthStatus.CRITICAL -> Color(0xFFF44336)
        else -> Color(0xFFF44336)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = statusColor.copy(alpha = 0.12f),
        border = androidx.compose.foundation.BorderStroke(1.dp, statusColor.copy(alpha = 0.3f))
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Vault Health Status", style = MaterialTheme.typography.bodySmall)
                    Text(status.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = statusColor)
                }
                Box(
                    modifier = Modifier.size(12.dp).clip(CircleShape).background(statusColor)
                )
            }

            val formattedSize = formatBytes(totalBytes)
            val formattedFree = formatBytes(freeBytes)
            val capacityDenominator = if (totalDeviceBytes > 0L) totalDeviceBytes else (totalBytes + freeBytes)

            LinearProgressIndicator(
                progress = {
                    if (capacityDenominator > 0L) (totalBytes.toFloat() / capacityDenominator.toFloat()).coerceIn(0f, 1f) else 0f
                },
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                color = statusColor,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Total Indexed: $totalItems items", style = MaterialTheme.typography.bodySmall)
                Text("Vault: $formattedSize ($formattedFree Free)", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
fun CategoryBreakdownRow(name: String, count: Int, bytes: Long) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(name, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
        Text("$count items (${formatBytes(bytes)})", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun DiagnosticMetricRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(value, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun DisclosureRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodySmall)
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 Bytes"
    val units = listOf("Bytes", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt()
    return DecimalFormat("#,##0.#").format(bytes / Math.pow(1024.0, digitGroups.toDouble())) + " " + units[digitGroups]
}
