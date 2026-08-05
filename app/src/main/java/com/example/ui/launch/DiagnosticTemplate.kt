package com.example.ui.launch

import kotlin.random.Random

data class DiagnosticTemplate(
    val errorTitle: String,
    val referenceNumber: String,
    val storageStatus: String,
    val syncStatus: String,
    val securityStatus: String,
    val integrityStatus: String,
    val diagnosticMessage: String
) {
    companion object {
        private val TEMPLATES = listOf(
            DiagnosticTemplate(
                errorTitle = "ERR_STORAGE_SYNC_TIMEOUT",
                referenceNumber = "REF-8842-A9",
                storageStatus = "Unavailable",
                syncStatus = "Offline",
                securityStatus = "Initializing",
                integrityStatus = "Pending",
                diagnosticMessage = "Local data pipeline failed to initialize within expected timeframe. System diagnostic authorization code required to reset bridge."
            ),
            DiagnosticTemplate(
                errorTitle = "SYS_INTEGRITY_CHECK_REQUIRED",
                referenceNumber = "REF-3109-B2",
                storageStatus = "Restricted",
                syncStatus = "Paused",
                securityStatus = "Locked",
                integrityStatus = "Action Required",
                diagnosticMessage = "Storage subsystem reported partition checksum mismatch. Provide maintenance authorization sequence to verify local state."
            ),
            DiagnosticTemplate(
                errorTitle = "SERVICE_BRIDGE_UNAVAILABLE",
                referenceNumber = "REF-9921-X7",
                storageStatus = "Mounting...",
                syncStatus = "Disconnected",
                securityStatus = "Standby",
                integrityStatus = "Pending",
                diagnosticMessage = "Local RPC service socket closed unexpectedly. Enter diagnostic validation key to initialize fallback protocol."
            ),
            DiagnosticTemplate(
                errorTitle = "MAINTENANCE_LOCK_DIAGNOSTIC",
                referenceNumber = "REF-1048-D4",
                storageStatus = "Offline",
                syncStatus = "Suspended",
                securityStatus = "Active",
                integrityStatus = "Incomplete",
                diagnosticMessage = "Internal routine diagnostic suspended due to background service interrupt. Validation authorization required."
            ),
            DiagnosticTemplate(
                errorTitle = "ERR_IO_CACHE_CORRUPTION",
                referenceNumber = "REF-5512-C8",
                storageStatus = "Degraded",
                syncStatus = "Disabled",
                securityStatus = "Protected",
                integrityStatus = "Validation Needed",
                diagnosticMessage = "Disk cache index unreachable. Enter diagnostic sequence to reconstruct cache index and unlock workspace."
            )
        )

        fun getRandomTemplate(): DiagnosticTemplate {
            val index = Random.nextInt(TEMPLATES.size)
            return TEMPLATES[index]
        }
    }
}
