package com.example.data.storage.impl

import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.db.AuditLogDao
import com.example.data.storage.db.AuditLogEntity
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLog
import com.example.data.storage.model.AuditLogSeverity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.UUID

/**
 * Implementation of [AuditLogService] using Room [AuditLogDao].
 * Operates purely on internal background storage without UI coupling.
 */
class AuditLogServiceImpl(
    private val auditLogDao: AuditLogDao,
    private val context: android.content.Context? = null
) : AuditLogService {

    override suspend fun logEvent(
        eventType: AuditEventType,
        description: String,
        severity: AuditLogSeverity,
        actorId: String,
        metadataJson: String?
    ): Result<Unit> {
        return try {
            val entity = AuditLogEntity(
                id = UUID.randomUUID().toString(),
                timestamp = System.currentTimeMillis(),
                eventType = eventType.name,
                description = description,
                actorId = actorId,
                severity = severity.name,
                metadataJson = metadataJson
            )
            auditLogDao.insertLog(entity)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun observeLogs(limit: Int): Flow<List<AuditLog>> {
        return auditLogDao.getAuditLogs(limit).map { entities ->
            entities.map { entity ->
                val typeEnum = try { AuditEventType.valueOf(entity.eventType) } catch (_: Exception) { AuditEventType.VAULT_LOCKED }
                val sevEnum = try { AuditLogSeverity.valueOf(entity.severity) } catch (_: Exception) { AuditLogSeverity.INFO }
                AuditLog(
                    id = entity.id,
                    timestamp = entity.timestamp,
                    eventType = typeEnum,
                    description = entity.description,
                    actorId = entity.actorId,
                    severity = sevEnum,
                    metadataJson = entity.metadataJson
                )
            }
        }
    }

    override suspend fun purgeLogsOlderThan(days: Int): Result<Int> {
        return try {
            val cutoff = System.currentTimeMillis() - (days * 24L * 60L * 60L * 1000L)
            
            // Retrieve logs older than cutoff
            val oldLogs = auditLogDao.getLogsOlderThan(cutoff)
            if (oldLogs.isNotEmpty() && context != null) {
                archiveAndCompressLogs(oldLogs)
            }

            val purged = auditLogDao.purgeLogsOlderThan(cutoff)
            Result.success(purged)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun archiveAndCompressLogs(logs: List<AuditLogEntity>) {
        try {
            val ctx = context ?: return
            val archiveDir = java.io.File(ctx.filesDir, "audit_archives")
            if (!archiveDir.exists()) {
                archiveDir.mkdirs()
            }

            val timestamp = System.currentTimeMillis()
            val tempJsonFile = java.io.File(archiveDir, "audit_archive_$timestamp.json")

            val array = org.json.JSONArray()
            for (log in logs) {
                val obj = org.json.JSONObject()
                obj.put("id", log.id)
                obj.put("timestamp", log.timestamp)
                obj.put("eventType", log.eventType)
                obj.put("description", log.description)
                obj.put("actorId", log.actorId)
                obj.put("severity", log.severity)
                obj.put("metadataJson", log.metadataJson ?: "")
                array.put(obj)
            }

            tempJsonFile.writeText(array.toString(), Charsets.UTF_8)

            val zipFile = java.io.File(archiveDir, "audit_archive_$timestamp.zip")
            java.util.zip.ZipOutputStream(zipFile.outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry(tempJsonFile.name))
                tempJsonFile.inputStream().use { input ->
                    input.copyTo(zos)
                }
                zos.closeEntry()
            }

            tempJsonFile.delete()
        } catch (_: Exception) {}
    }
}
