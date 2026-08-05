package com.example.data.storage.contract

import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLog
import com.example.data.storage.model.AuditLogSeverity
import kotlinx.coroutines.flow.Flow

/**
 * Service contract for recording and querying security audit events.
 * Handles Vault unlock/lock, TOTP success/failure, Vault PIN success/failure,
 * import/export, delete/restore, quarantine, integrity failures, corruption detection,
 * manual purges, and recovery code usage.
 */
interface AuditLogService {
    suspend fun logEvent(
        eventType: AuditEventType,
        description: String,
        severity: AuditLogSeverity = AuditLogSeverity.INFO,
        actorId: String = "SYSTEM",
        metadataJson: String? = null
    ): Result<Unit>

    fun observeLogs(limit: Int = 100): Flow<List<AuditLog>>
    suspend fun purgeLogsOlderThan(days: Int): Result<Int>
}
