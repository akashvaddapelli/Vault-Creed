package com.example.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.SecurityPreferences
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLogSeverity
import com.example.security.PinHasher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.*
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class SettingsViewModel(
    private val context: Context,
    private val securityPreferences: SecurityPreferences,
    private val auditLogService: AuditLogService? = null
) : ViewModel() {

    private val _autoLockTimeout = MutableStateFlow(securityPreferences.autoLockTimeoutSeconds)
    val autoLockTimeout = _autoLockTimeout.asStateFlow()

    private val _sessionTimeout = MutableStateFlow(securityPreferences.sessionTimeoutSeconds)
    val sessionTimeout = _sessionTimeout.asStateFlow()

    private val _clipboardClearTimeout = MutableStateFlow(securityPreferences.clipboardClearTimeoutSeconds)
    val clipboardClearTimeout = _clipboardClearTimeout.asStateFlow()

    private val _appTheme = MutableStateFlow(securityPreferences.appTheme)
    val appTheme = _appTheme.asStateFlow()

    private val _gridSize = MutableStateFlow(securityPreferences.gridSize)
    val gridSize = _gridSize.asStateFlow()

    private val _requirePinForSensitive = MutableStateFlow(securityPreferences.requirePinForSensitive)
    val requirePinForSensitive = _requirePinForSensitive.asStateFlow()

    private val _isBackupInProgress = MutableStateFlow(false)
    val isBackupInProgress = _isBackupInProgress.asStateFlow()

    private val _isRestoreInProgress = MutableStateFlow(false)
    val isRestoreInProgress = _isRestoreInProgress.asStateFlow()

    fun saveAutoLockTimeout(seconds: Int) {
        securityPreferences.autoLockTimeoutSeconds = seconds
        _autoLockTimeout.value = seconds
    }

    fun saveSessionTimeout(seconds: Int) {
        securityPreferences.sessionTimeoutSeconds = seconds
        _sessionTimeout.value = seconds
    }

    fun saveClipboardClearTimeout(seconds: Int) {
        securityPreferences.clipboardClearTimeoutSeconds = seconds
        _clipboardClearTimeout.value = seconds
    }

    fun saveAppTheme(theme: String) {
        securityPreferences.appTheme = theme
        _appTheme.value = theme
    }

    fun saveGridSize(size: Int) {
        securityPreferences.gridSize = size
        _gridSize.value = size
    }

    fun saveRequirePinForSensitive(required: Boolean) {
        securityPreferences.requirePinForSensitive = required
        _requirePinForSensitive.value = required
    }

    fun clearCaches(): Result<Unit> {
        return try {
            val cacheDir = context.cacheDir
            cacheDir.deleteRecursively()
            viewModelScope.launch(Dispatchers.IO) {
                auditLogService?.logEvent(
                    eventType = AuditEventType.MANUAL_PURGE,
                    description = "User manually purged all temporary caches and sharing caches.",
                    severity = AuditLogSeverity.WARNING
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun clearClipboard(context: Context): Result<Unit> {
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                clipboard.clearPrimaryClip()
            } else {
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("", ""))
            }
            viewModelScope.launch(Dispatchers.IO) {
                auditLogService?.logEvent(
                    eventType = AuditEventType.CLIPBOARD_AUTO_CLEARED,
                    description = "Clipboard manually cleared by user request.",
                    severity = AuditLogSeverity.INFO
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun changePin(oldPin: String, newPin: String): Result<Unit> {
        return try {
            val currentSalt = securityPreferences.pinSalt
            val currentHash = securityPreferences.pinHash
            
            if (!PinHasher.verifyPin(oldPin, currentSalt, currentHash)) {
                viewModelScope.launch(Dispatchers.IO) {
                    auditLogService?.logEvent(
                        eventType = AuditEventType.VAULT_PIN_FAILURE,
                        description = "Failed attempt to change Vault PIN: Incorrect old PIN.",
                        severity = AuditLogSeverity.WARNING
                    )
                }
                return Result.failure(Exception("Incorrect old PIN entered."))
            }

            val newSalt = PinHasher.generateSalt()
            val newHash = PinHasher.hashPin(newPin, newSalt)
            
            securityPreferences.pinSalt = newSalt
            securityPreferences.pinHash = newHash

            viewModelScope.launch(Dispatchers.IO) {
                auditLogService?.logEvent(
                    eventType = AuditEventType.VAULT_PIN_SUCCESS,
                    description = "Vault PIN changed successfully.",
                    severity = AuditLogSeverity.WARNING
                )
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // Part 8 & Part 9: Secure Backup & Recovery
    fun exportBackup(password: String, destinationFile: File, onComplete: (Result<Unit>) -> Unit) {
        _isBackupInProgress.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Ensure the database is flushed
                VaultDatabase.getInstance(context).openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)")

                // Prepare files to package
                val dbFile = context.getDatabasePath("vault_metadata.db")
                val dbWal = context.getDatabasePath("vault_metadata.db-wal")
                val dbShm = context.getDatabasePath("vault_metadata.db-shm")
                val dbFiles = listOf(dbFile, dbWal, dbShm).filter { it.exists() }

                val vaultRoot = File(context.filesDir, "vault")

                // Create a temporary zip file
                val tempZip = File(context.cacheDir, "backup_temp.zip")
                ZipOutputStream(BufferedOutputStream(FileOutputStream(tempZip))).use { out ->
                    // 1. Pack database files
                    dbFiles.forEach { file ->
                        val entryName = "databases/${file.name}"
                        out.putNextEntry(ZipEntry(entryName))
                        file.inputStream().use { it.copyTo(out) }
                        out.closeEntry()
                    }
                    // 2. Pack vault payloads recursively
                    if (vaultRoot.exists()) {
                        packFolder(vaultRoot, vaultRoot, out)
                    }
                }

                // Encrypt temporary zip bytes if password is provided
                val rawBytes = tempZip.readBytes()
                tempZip.delete()

                val finalBytes = if (password.isNotEmpty()) {
                    encryptBackupBytes(rawBytes, password)
                } else {
                    rawBytes
                }

                destinationFile.parentFile?.mkdirs()
                destinationFile.writeBytes(finalBytes)

                auditLogService?.logEvent(
                    eventType = AuditEventType.ITEM_EXPORTED,
                    description = "Full secure backup exported. Password Protected: ${password.isNotEmpty()}",
                    severity = AuditLogSeverity.WARNING
                )

                onComplete(Result.success(Unit))
            } catch (e: Exception) {
                onComplete(Result.failure(e))
            } finally {
                _isBackupInProgress.value = false
            }
        }
    }

    fun importBackup(password: String, backupFile: File, onComplete: (Result<Unit>) -> Unit) {
        _isRestoreInProgress.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val backupBytes = backupFile.readBytes()
                val zipBytes = if (password.isNotEmpty()) {
                    decryptBackupBytes(backupBytes, password).getOrElse {
                        throw Exception("Failed to decrypt backup. Incorrect password or corrupted payload.")
                    }
                } else {
                    backupBytes
                }

                // Write decrypted bytes to temporary ZIP
                val tempZip = File(context.cacheDir, "restore_temp.zip")
                tempZip.writeBytes(zipBytes)

                // Close database to prevent lockups on override
                VaultDatabase.getInstance(context).close()

                val dbDir = context.getDatabasePath("vault_metadata.db").parentFile ?: context.filesDir
                val vaultRoot = File(context.filesDir, "vault")

                ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val outFile = if (entry.name.startsWith("databases/")) {
                            val name = entry.name.substring("databases/".length)
                            File(dbDir, name)
                        } else {
                            File(context.filesDir, entry.name)
                        }
                        outFile.parentFile?.mkdirs()
                        if (!entry.isDirectory) {
                            outFile.outputStream().use { zis.copyTo(it) }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }

                tempZip.delete()

                // Re-initialize Database
                VaultDatabase.getInstance(context)

                auditLogService?.logEvent(
                    eventType = AuditEventType.ITEM_RESTORED,
                    description = "Full vault restoration from backup completed.",
                    severity = AuditLogSeverity.CRITICAL
                )

                onComplete(Result.success(Unit))
            } catch (e: Exception) {
                onComplete(Result.failure(e))
            } finally {
                _isRestoreInProgress.value = false
            }
        }
    }

    private fun packFolder(root: File, current: File, out: ZipOutputStream) {
        val files = current.listFiles() ?: return
        for (file in files) {
            if (file.isDirectory) {
                packFolder(root, file, out)
            } else {
                val relativePath = file.absolutePath.substring(root.parentFile.absolutePath.length + 1)
                out.putNextEntry(ZipEntry(relativePath))
                file.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
    }

    private fun encryptBackupBytes(rawBytes: ByteArray, password: String): ByteArray {
        val salt = ByteArray(16).apply { SecureRandom().nextBytes(this) }
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val spec = PBEKeySpec(password.toCharArray(), salt, 100000, 256)
        val tmp = factory.generateSecret(spec)
        val secretKey = SecretKeySpec(tmp.encoded, "AES")

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = ByteArray(12).apply { SecureRandom().nextBytes(this) }
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(rawBytes)

        val outStream = ByteArrayOutputStream()
        outStream.write(salt)
        outStream.write(iv)
        outStream.write(encrypted)
        return outStream.toByteArray()
    }

    private fun decryptBackupBytes(encryptedBytes: ByteArray, password: String): Result<ByteArray> {
        return try {
            val salt = encryptedBytes.copyOfRange(0, 16)
            val iv = encryptedBytes.copyOfRange(16, 28)
            val ciphertext = encryptedBytes.copyOfRange(28, encryptedBytes.size)

            // Try primary iterations (100,000)
            try {
                val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                val spec = PBEKeySpec(password.toCharArray(), salt, 100000, 256)
                val tmp = factory.generateSecret(spec)
                val secretKey = SecretKeySpec(tmp.encoded, "AES")

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
                val decrypted = cipher.doFinal(ciphertext)
                Result.success(decrypted)
            } catch (e: Exception) {
                // Fallback for backward compatibility (10,000 iterations)
                val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                val spec = PBEKeySpec(password.toCharArray(), salt, 10000, 256)
                val tmp = factory.generateSecret(spec)
                val secretKey = SecretKeySpec(tmp.encoded, "AES")

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
                val decrypted = cipher.doFinal(ciphertext)
                Result.success(decrypted)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val db = VaultDatabase.getInstance(context.applicationContext)
            val auditDao = db.auditLogDao()
            val auditLogService = AuditLogServiceImpl(auditDao, context.applicationContext)
            val securityPreferences = SecurityPreferences(context.applicationContext)

            return SettingsViewModel(
                context = context.applicationContext,
                securityPreferences = securityPreferences,
                auditLogService = auditLogService
            ) as T
        }
    }
}
