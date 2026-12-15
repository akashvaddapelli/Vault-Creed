package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemStatus
import com.example.data.storage.db.AuditLogDao
import com.example.data.storage.db.AuditLogEntity
import com.example.data.storage.db.RecentActivityDao
import com.example.data.storage.db.RecentActivityEntity
import com.example.data.storage.db.TagDao
import com.example.data.storage.db.TagEntity
import com.example.data.storage.db.VaultDao
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.db.VaultItemEntity
import com.example.data.storage.db.WebVaultSyncJobDao
import com.example.data.storage.db.WebVaultSyncJobEntity
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.ui.settings.BackupRestoreError
import com.example.ui.settings.SettingsViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@Database(
    entities = [
        VaultItemEntity::class,
        TagEntity::class,
        RecentActivityEntity::class,
        AuditLogEntity::class,
        WebVaultSyncJobEntity::class
    ],
    version = 3,
    exportSchema = false
)
internal abstract class TestUnsupportedUpgradeProbeDatabase : RoomDatabase() {
    abstract fun vaultDao(): VaultDao
    abstract fun tagDao(): TagDao
    abstract fun recentActivityDao(): RecentActivityDao
    abstract fun auditLogDao(): AuditLogDao
    abstract fun webVaultSyncJobDao(): WebVaultSyncJobDao
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VaultDatabaseMigrationPolicyTest {

    private lateinit var context: Context
    private lateinit var workDir: File

    private fun deleteDatabaseFiles() {
        listOf("vault_metadata.db", "vault_metadata.db-wal", "vault_metadata.db-shm").forEach { name ->
            context.getDatabasePath(name).delete()
        }
    }

    private fun sampleVaultItem(id: String, title: String): VaultItemEntity {
        val now = 1_700_000_000_000L
        return VaultItemEntity(
            id = id,
            title = title,
            displayName = "$title.enc",
            category = VaultCategoryType.DOCUMENTS.name,
            createdAt = now,
            modifiedAt = now,
            isFavorite = true,
            isPinned = false,
            sizeBytes = 2048L,
            securityProfileVersion = 1,
            status = VaultItemStatus.ACTIVE.name,
            version = 1,
            notes = "Synthetic B14 test note",
            description = "Synthetic description",
            ownerId = "local",
            createdBy = "local",
            lastModifiedBy = "local",
            checksum = "a".repeat(64),
            checksumAlgorithm = "SHA-256",
            hasThumbnail = false,
            thumbnailVersion = 0,
            lastOpenedAt = null,
            lastViewedAt = null,
            lastExportedAt = null,
            tagsJson = "[\"synthetic\"]",
            permissionsJson = "[]",
            payloadType = "DOCUMENT",
            payloadMetadataJson = "{}"
        )
    }

    private fun sampleTag(id: String, name: String) = TagEntity(
        id = id,
        name = name,
        colorHex = "#336699",
        iconName = "label",
        sortOrder = 1,
        createdAt = 1_700_000_000_000L
    )

    private fun sampleRecentActivity(id: String, itemId: String) = RecentActivityEntity(
        id = id,
        itemId = itemId,
        itemTitle = "Synthetic Document",
        category = VaultCategoryType.DOCUMENTS.name,
        timestamp = 1_700_000_000_000L,
        accessType = "VIEWED"
    )

    private fun sampleAuditLog(id: String) = AuditLogEntity(
        id = id,
        timestamp = 1_700_000_000_000L,
        eventType = AuditEventType.ITEM_IMPORTED.name,
        description = "Synthetic audit entry",
        actorId = "local",
        severity = AuditLogSeverity.INFO.name,
        metadataJson = null
    )

    private suspend fun seedSyntheticVersion1Database(): VaultDatabase {
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleVaultItem("b14-item-1", "Synthetic Tax Record"))
        db.tagDao().insertTag(sampleTag("b14-tag-1", "Finance"))
        db.recentActivityDao().insertActivity(sampleRecentActivity("b14-act-1", "b14-item-1"))
        db.auditLogDao().insertLog(sampleAuditLog("b14-log-1"))
        VaultDatabase.checkpointIfOpen(context)
        return db
    }

    private fun querySingleIntPragma(dbFile: File, sql: String): Int {
        return SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { sqlite ->
            sqlite.rawQuery(sql, null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getInt(0)
            }
        }
    }

    private fun queryTableRowCount(dbFile: File, table: String): Int {
        return SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { sqlite ->
            sqlite.rawQuery("SELECT COUNT(*) FROM $table", null).use { cursor ->
                assertTrue(cursor.moveToFirst())
                cursor.getInt(0)
            }
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        VaultDatabase.closeAndClearInstance()
        deleteDatabaseFiles()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.cacheDir, "restore_staging").deleteRecursively()
        workDir = File(context.cacheDir, "b14_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        VaultDatabase.closeAndClearInstance()
        deleteDatabaseFiles()
        File(context.filesDir, "vault").deleteRecursively()
        File(context.cacheDir, "restore_staging").deleteRecursively()
        workDir.deleteRecursively()
    }

    @Test
    fun `existing on-disk version 2 database reopens cleanly via production VaultDatabase builder`() = runBlocking {
        seedSyntheticVersion1Database()
        VaultDatabase.closeAndClearInstance()

        val dbFile = context.getDatabasePath("vault_metadata.db")
        assertTrue(dbFile.exists())
        assertEquals(2, querySingleIntPragma(dbFile, "PRAGMA user_version"))

        val reopened = VaultDatabase.getInstance(context)
        val items = reopened.vaultDao().getAllItemsSync()
        val tags = reopened.tagDao().getAllTags().first()
        val activities = reopened.recentActivityDao().getRecentActivities(10).first()
        val logs = reopened.auditLogDao().getAuditLogs(10).first()

        assertEquals(listOf("b14-item-1"), items.map { it.id })
        assertEquals("Synthetic Tax Record", items.first().title)
        assertEquals(listOf("b14-tag-1"), tags.map { it.id })
        assertEquals(listOf("b14-act-1"), activities.map { it.id })
        assertEquals(listOf("b14-log-1"), logs.map { it.id })
    }

    @Test
    fun `non-destructive migration from version 1 to version 2 preserves existing vault rows and creates sync table`() = runBlocking {
        val dbFile = context.getDatabasePath("vault_metadata.db")
        dbFile.parentFile?.mkdirs()

        // Create a genuine v1 SQLite database on disk (4 original tables, user_version = 1)
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sqlite ->
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `vault_items` (
                    `id` TEXT NOT NULL, `title` TEXT NOT NULL, `displayName` TEXT NOT NULL,
                    `category` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `modifiedAt` INTEGER NOT NULL,
                    `isFavorite` INTEGER NOT NULL, `isPinned` INTEGER NOT NULL, `sizeBytes` INTEGER NOT NULL,
                    `securityProfileVersion` INTEGER NOT NULL, `status` TEXT NOT NULL, `version` INTEGER NOT NULL,
                    `notes` TEXT NOT NULL, `description` TEXT, `ownerId` TEXT NOT NULL, `createdBy` TEXT NOT NULL,
                    `lastModifiedBy` TEXT NOT NULL, `checksum` TEXT, `checksumAlgorithm` TEXT NOT NULL,
                    `hasThumbnail` INTEGER NOT NULL, `thumbnailVersion` INTEGER NOT NULL,
                    `lastOpenedAt` INTEGER, `lastViewedAt` INTEGER, `lastExportedAt` INTEGER,
                    `tagsJson` TEXT NOT NULL, `permissionsJson` TEXT NOT NULL,
                    `payloadType` TEXT NOT NULL, `payloadMetadataJson` TEXT NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `vault_tags` (
                    `id` TEXT NOT NULL, `name` TEXT NOT NULL, `colorHex` TEXT NOT NULL,
                    `iconName` TEXT, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `recent_activities` (
                    `id` TEXT NOT NULL, `itemId` TEXT NOT NULL, `itemTitle` TEXT NOT NULL,
                    `category` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `accessType` TEXT NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            sqlite.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `security_audit_logs` (
                    `id` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `eventType` TEXT NOT NULL,
                    `description` TEXT NOT NULL, `actorId` TEXT NOT NULL, `severity` TEXT NOT NULL,
                    `metadataJson` TEXT, PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            sqlite.execSQL(
                """
                INSERT INTO vault_items VALUES (
                    'v1-item', 'Legacy Doc', 'Legacy Doc.pdf', 'DOCUMENTS',
                    1700000000000, 1700000000000, 0, 0, 512, 1, 'ACTIVE', 1, '', NULL,
                    'local', 'local', 'local', NULL, 'SHA-256', 0, 1, NULL, NULL, NULL,
                    '[]', '[]', 'DOCUMENT', '{}'
                )
                """.trimIndent()
            )
            sqlite.version = 1
        }
        assertEquals(1, querySingleIntPragma(dbFile, "PRAGMA user_version"))

        val migrated = VaultDatabase.getInstance(context)
        val items = migrated.vaultDao().getAllItemsSync()
        assertEquals(listOf("v1-item"), items.map { it.id })
        assertEquals(0, migrated.webVaultSyncJobDao().getActiveJobsSync().size)
        VaultDatabase.checkpointIfOpen(context)
        VaultDatabase.closeAndClearInstance()
        assertEquals(2, querySingleIntPragma(dbFile, "PRAGMA user_version"))
    }

    @Test
    fun `unsupported downgrade from version 3 to version 2 fails without destroying synthetic rows`() = runBlocking {
        seedSyntheticVersion1Database()
        VaultDatabase.closeAndClearInstance()

        val dbFile = context.getDatabasePath("vault_metadata.db")
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { sqlite ->
            sqlite.version = 3
        }
        assertEquals(3, querySingleIntPragma(dbFile, "PRAGMA user_version"))

        try {
            VaultDatabase.getInstance(context).openHelper.writableDatabase
            fail("Expected Room downgrade without migration to fail loudly.")
        } catch (expected: IllegalStateException) {
            assertNotNull(expected.message)
        } finally {
            VaultDatabase.closeAndClearInstance()
        }

        // All synthetic rows in all 4 tables must remain intact on disk
        assertEquals(1, queryTableRowCount(dbFile, "vault_items"))
        assertEquals(1, queryTableRowCount(dbFile, "vault_tags"))
        assertEquals(1, queryTableRowCount(dbFile, "recent_activities"))
        assertEquals(1, queryTableRowCount(dbFile, "security_audit_logs"))

        // Restoring user_version = 2 lets the production builder read all preserved rows again
        SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { sqlite ->
            sqlite.version = 2
        }
        val reopened = VaultDatabase.getInstance(context)
        assertEquals(listOf("b14-item-1"), reopened.vaultDao().getAllItemsSync().map { it.id })
        assertEquals(listOf("b14-tag-1"), reopened.tagDao().getAllTags().first().map { it.id })
        assertEquals(listOf("b14-act-1"), reopened.recentActivityDao().getRecentActivities(10).first().map { it.id })
        assertEquals(listOf("b14-log-1"), reopened.auditLogDao().getAuditLogs(10).first().map { it.id })
    }

    @Test
    fun `unsupported upgrade from version 2 to version 3 without migration fails while preserving synthetic rows`() = runBlocking {
        seedSyntheticVersion1Database()
        VaultDatabase.closeAndClearInstance()

        val dbFile = context.getDatabasePath("vault_metadata.db")
        val upgradeProbe = Room.databaseBuilder(
            context.applicationContext,
            TestUnsupportedUpgradeProbeDatabase::class.java,
            "vault_metadata.db"
        ).build()

        try {
            upgradeProbe.openHelper.writableDatabase
            fail("Expected Room upgrade 2 -> 3 without migration to fail loudly.")
        } catch (expected: IllegalStateException) {
            assertTrue(
                "Unexpected error message: ${expected.message}",
                expected.message?.contains("migration", ignoreCase = true) == true
            )
        } finally {
            if (upgradeProbe.isOpen) {
                upgradeProbe.close()
            }
        }

        // Version and all synthetic rows remain preserved on disk for production v2 builder
        assertEquals(2, querySingleIntPragma(dbFile, "PRAGMA user_version"))
        val reopened = VaultDatabase.getInstance(context)
        assertEquals(listOf("b14-item-1"), reopened.vaultDao().getAllItemsSync().map { it.id })
        assertEquals(listOf("b14-tag-1"), reopened.tagDao().getAllTags().first().map { it.id })
        assertEquals(listOf("b14-act-1"), reopened.recentActivityDao().getRecentActivities(10).first().map { it.id })
        assertEquals(listOf("b14-log-1"), reopened.auditLogDao().getAuditLogs(10).first().map { it.id })
    }

    @Test
    fun `restore verification reopens database via same safe builder and rolls back unsupported DB version`() = runBlocking {
        // Export a valid v2 backup containing "backup-v1-item"
        val db = VaultDatabase.getInstance(context)
        db.vaultDao().insertOrUpdateItem(sampleVaultItem("backup-v1-item", "Exported Item"))
        val exportedVaultFile = File(context.filesDir, "vault/documents/exported.enc").apply {
            parentFile?.mkdirs()
            writeText("EXPORTED_ENC_BYTES")
        }
        val viewModel = SettingsViewModel(context, SecurityPreferences(context), null)
        val rawBackup = File(workDir, "raw_v1_backup.zip")
        assertTrue(viewModel.runExportBackup("", rawBackup).isSuccess)

        // Rewrite backup archive so databases/vault_metadata.db carries unsupported user_version = 3
        val unpackedDb = File(workDir, "tampered_v3_vault_metadata.db")
        val rewrittenBackup = File(workDir, "unsupported_v3_backup.zip")
        ZipFile(rawBackup).use { zipIn ->
            ZipOutputStream(rewrittenBackup.outputStream().buffered()).use { zipOut ->
                val entries = zipIn.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.name == "databases/vault_metadata.db") {
                        zipIn.getInputStream(entry).use { input ->
                            unpackedDb.outputStream().use { out -> input.copyTo(out) }
                        }
                        SQLiteDatabase.openDatabase(
                            unpackedDb.absolutePath,
                            null,
                            SQLiteDatabase.OPEN_READWRITE
                        ).use { sqlite ->
                            sqlite.version = 3
                        }
                        zipOut.putNextEntry(ZipEntry("databases/vault_metadata.db"))
                        unpackedDb.inputStream().use { it.copyTo(zipOut) }
                        zipOut.closeEntry()
                    } else if (entry.name == "databases/vault_metadata.db-wal" || entry.name == "databases/vault_metadata.db-shm") {
                        // Omit WAL/SHM sidecars so rewritten user_version = 3 is authoritative
                    } else if (!entry.isDirectory) {
                        zipOut.putNextEntry(ZipEntry(entry.name))
                        zipIn.getInputStream(entry).use { it.copyTo(zipOut) }
                        zipOut.closeEntry()
                    }
                }
            }
        }

        // Replace live state with sentinel v2 data before importing the unsupported v3 backup
        db.vaultDao().deleteItemById("backup-v1-item")
        db.vaultDao().insertOrUpdateItem(sampleVaultItem("live-v1-sentinel", "Must Survive Restore"))
        exportedVaultFile.delete()
        val liveSentinelFile = File(context.filesDir, "vault/documents/live_sentinel.enc").apply {
            parentFile?.mkdirs()
            writeText("LIVE_SENTINEL_BYTES")
        }

        val restoreResult = viewModel.runImportBackup("", rewrittenBackup)
        assertTrue("Restore of unsupported v3 DB must fail safely", restoreResult.isFailure)
        assertTrue(restoreResult.exceptionOrNull() is BackupRestoreError.CommitFailed)

        val liveAfterRollback = VaultDatabase.getInstance(context)
        assertTrue(liveAfterRollback.isOpen)
        assertEquals(listOf("live-v1-sentinel"), liveAfterRollback.vaultDao().getAllItemsSync().map { it.id })
        assertEquals("LIVE_SENTINEL_BYTES", liveSentinelFile.readText())
    }
}
