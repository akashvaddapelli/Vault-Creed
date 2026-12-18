package com.example.data.storage.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Dao
interface VaultDao {
    @Query("SELECT * FROM vault_items WHERE status = :status ORDER BY modifiedAt DESC")
    fun getItemsByStatus(status: String): Flow<List<VaultItemEntity>>

    @Query("SELECT * FROM vault_items WHERE category = :category AND status = 'ACTIVE' ORDER BY modifiedAt DESC")
    fun getItemsByCategory(category: String): Flow<List<VaultItemEntity>>

    @Query("SELECT * FROM vault_items WHERE isFavorite = 1 AND status = 'ACTIVE' ORDER BY modifiedAt DESC")
    fun getFavoriteItems(): Flow<List<VaultItemEntity>>

    @Query("SELECT * FROM vault_items WHERE isPinned = 1 AND status = 'ACTIVE' ORDER BY modifiedAt DESC")
    fun getPinnedItems(): Flow<List<VaultItemEntity>>

    @Query("SELECT * FROM vault_items WHERE id = :id LIMIT 1")
    suspend fun getItemById(id: String): VaultItemEntity?

    @Query("SELECT * FROM vault_items ORDER BY modifiedAt DESC")
    suspend fun getAllItemsSync(): List<VaultItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdateItem(item: VaultItemEntity)

    @Query("UPDATE vault_items SET status = :status, modifiedAt = :timestamp WHERE id = :id")
    suspend fun updateItemStatus(id: String, status: String, timestamp: Long = System.currentTimeMillis())

    @Query("DELETE FROM vault_items WHERE id = :id")
    suspend fun deleteItemById(id: String)

    @Query("DELETE FROM vault_items WHERE status = 'TRASHED'")
    suspend fun purgeAllTrashedItems(): Int
}

@Dao
interface TagDao {
    @Query("SELECT * FROM vault_tags ORDER BY sortOrder ASC, name ASC")
    fun getAllTags(): Flow<List<TagEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTag(tag: TagEntity)

    @Query("DELETE FROM vault_tags WHERE id = :id")
    suspend fun deleteTagById(id: String)
}

@Dao
interface RecentActivityDao {
    @Query("SELECT * FROM recent_activities ORDER BY timestamp DESC LIMIT :limit")
    fun getRecentActivities(limit: Int = 50): Flow<List<RecentActivityEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertActivity(activity: RecentActivityEntity)

    @Query("DELETE FROM recent_activities WHERE id = :id")
    suspend fun deleteActivityById(id: String)
}

@Dao
interface AuditLogDao {
    @Query("SELECT * FROM security_audit_logs ORDER BY timestamp DESC LIMIT :limit")
    fun getAuditLogs(limit: Int = 100): Flow<List<AuditLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLog(log: AuditLogEntity)

    @Query("SELECT * FROM security_audit_logs WHERE timestamp < :cutoffTimestamp ORDER BY timestamp ASC")
    suspend fun getLogsOlderThan(cutoffTimestamp: Long): List<AuditLogEntity>

    @Query("DELETE FROM security_audit_logs WHERE timestamp < :cutoffTimestamp")
    suspend fun purgeLogsOlderThan(cutoffTimestamp: Long): Int

    @Query("DELETE FROM security_audit_logs")
    suspend fun clearAllLogs(): Int
}

@Dao
interface WebVaultSyncJobDao {
    @Query("SELECT * FROM webvault_sync_jobs ORDER BY createdAt ASC")
    suspend fun getAllJobsSync(): List<WebVaultSyncJobEntity>

    @Query("SELECT * FROM webvault_sync_jobs WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED', 'WAITING_SERVER_UPDATE') ORDER BY createdAt ASC")
    suspend fun getActiveJobsSync(): List<WebVaultSyncJobEntity>

    @Query("SELECT COUNT(*) FROM webvault_sync_jobs WHERE status IN ('PENDING', 'IN_PROGRESS', 'FAILED', 'WAITING_SERVER_UPDATE')")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM webvault_sync_jobs WHERE operation = 'UPLOAD' AND status IN ('PENDING', 'IN_PROGRESS', 'FAILED', 'WAITING_SERVER_UPDATE')")
    fun observePendingUploadCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM webvault_sync_jobs WHERE status = 'WAITING_SERVER_UPDATE'")
    fun observeWaitingServerUpdateCount(): Flow<Int>

    @Query("SELECT * FROM webvault_sync_jobs WHERE itemId = :itemId ORDER BY createdAt ASC")
    suspend fun getJobsForItemSync(itemId: String): List<WebVaultSyncJobEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertJob(job: WebVaultSyncJobEntity)

    @Query("DELETE FROM webvault_sync_jobs WHERE itemId = :itemId AND status != 'COMPLETED'")
    suspend fun deleteActiveJobsForItem(itemId: String): Int

    @Query("DELETE FROM webvault_sync_jobs WHERE id = :id")
    suspend fun deleteJobById(id: String)

    @Query("DELETE FROM webvault_sync_jobs WHERE status = 'COMPLETED'")
    suspend fun deleteCompletedJobs(): Int

    @Query("DELETE FROM webvault_sync_jobs")
    suspend fun clearAllJobs(): Int
}

