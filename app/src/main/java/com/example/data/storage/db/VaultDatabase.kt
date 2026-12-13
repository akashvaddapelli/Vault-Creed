package com.example.data.storage.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import com.example.ui.settings.RestoreRecoveryManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest

@Database(
    entities = [
        VaultItemEntity::class,
        TagEntity::class,
        RecentActivityEntity::class,
        AuditLogEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class VaultDatabase : RoomDatabase() {
    abstract fun vaultDao(): VaultDao
    abstract fun tagDao(): TagDao
    abstract fun recentActivityDao(): RecentActivityDao
    abstract fun auditLogDao(): AuditLogDao

    companion object {
        @Volatile
        private var INSTANCE: VaultDatabase? = null

        private val _databaseEpoch = MutableStateFlow(0L)
        val databaseEpoch: StateFlow<Long> = _databaseEpoch.asStateFlow()

        fun getInstance(context: Context): VaultDatabase {
            val appContext = context.applicationContext
            RestoreRecoveryManager.ensureReconciledOrThrow(appContext)
            return getInstanceInternal(appContext)
        }

        internal fun getInstanceForRestoreVerification(context: Context): VaultDatabase {
            val appContext = context.applicationContext
            return RestoreRecoveryManager.withVerificationBypass {
                getInstanceInternal(appContext)
            }
        }

        private fun getInstanceInternal(appContext: Context): VaultDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    appContext,
                    VaultDatabase::class.java,
                    "vault_metadata.db"
                ).build().also { instance ->
                    INSTANCE = instance
                }
            }
        }

        fun checkpointIfOpen(context: Context) {
            val db = INSTANCE ?: return
            if (!db.isOpen) return
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { cursor ->
                cursor.moveToFirst()
            }
        }

        fun closeAndClearInstance() {
            synchronized(this) {
                val current = INSTANCE
                INSTANCE = null
                if (current != null && current.isOpen) {
                    current.close()
                }
            }
        }

        fun notifyDatabaseReopened() {
            _databaseEpoch.value = _databaseEpoch.value + 1L
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        fun liveVaultDao(context: Context): VaultDao {
            val appContext = context.applicationContext
            return object : VaultDao {
                override fun getItemsByStatus(status: String): Flow<List<VaultItemEntity>> =
                    databaseEpoch.flatMapLatest { getInstance(appContext).vaultDao().getItemsByStatus(status) }

                override fun getItemsByCategory(category: String): Flow<List<VaultItemEntity>> =
                    databaseEpoch.flatMapLatest { getInstance(appContext).vaultDao().getItemsByCategory(category) }

                override fun getFavoriteItems(): Flow<List<VaultItemEntity>> =
                    databaseEpoch.flatMapLatest { getInstance(appContext).vaultDao().getFavoriteItems() }

                override fun getPinnedItems(): Flow<List<VaultItemEntity>> =
                    databaseEpoch.flatMapLatest { getInstance(appContext).vaultDao().getPinnedItems() }

                override suspend fun getItemById(id: String): VaultItemEntity? =
                    getInstance(appContext).vaultDao().getItemById(id)

                override suspend fun getAllItemsSync(): List<VaultItemEntity> =
                    getInstance(appContext).vaultDao().getAllItemsSync()

                override suspend fun insertOrUpdateItem(item: VaultItemEntity) =
                    getInstance(appContext).vaultDao().insertOrUpdateItem(item)

                override suspend fun updateItemStatus(id: String, status: String, timestamp: Long) =
                    getInstance(appContext).vaultDao().updateItemStatus(id, status, timestamp)

                override suspend fun deleteItemById(id: String) =
                    getInstance(appContext).vaultDao().deleteItemById(id)

                override suspend fun purgeAllTrashedItems(): Int =
                    getInstance(appContext).vaultDao().purgeAllTrashedItems()
            }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        fun liveAuditLogDao(context: Context): AuditLogDao {
            val appContext = context.applicationContext
            return object : AuditLogDao {
                override fun getAuditLogs(limit: Int): Flow<List<AuditLogEntity>> =
                    databaseEpoch.flatMapLatest { getInstance(appContext).auditLogDao().getAuditLogs(limit) }

                override suspend fun insertLog(log: AuditLogEntity) =
                    getInstance(appContext).auditLogDao().insertLog(log)

                override suspend fun getLogsOlderThan(cutoffTimestamp: Long): List<AuditLogEntity> =
                    getInstance(appContext).auditLogDao().getLogsOlderThan(cutoffTimestamp)

                override suspend fun purgeLogsOlderThan(cutoffTimestamp: Long): Int =
                    getInstance(appContext).auditLogDao().purgeLogsOlderThan(cutoffTimestamp)

                override suspend fun clearAllLogs(): Int =
                    getInstance(appContext).auditLogDao().clearAllLogs()
            }
        }
    }
}
