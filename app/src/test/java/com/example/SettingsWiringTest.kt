package com.example

import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.AuditLogServiceImpl
import com.example.data.storage.impl.ExportServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.vault.password.ClipboardSecurityManager
import com.example.security.KeystoreHelper
import com.example.security.PinHasher
import com.example.ui.settings.SettingsViewModel
import com.example.ui.vault.password.PasswordVaultViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArraySet
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SettingsWiringTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        private val listeners = CopyOnWriteArraySet<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (data[key] as? MutableSet<String>) ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
            if (listener != null) listeners.remove(listener)
        }

        inner class Editor : SharedPreferences.Editor {
            private val edits = mutableMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor { edits[key] = value; return this }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor { edits[key] = values; return this }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor { edits[key] = value; return this }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor { edits[key] = value; return this }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor { edits[key] = value; return this }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { edits[key] = value; return this }
            override fun remove(key: String): SharedPreferences.Editor { edits[key] = null; return this }
            override fun clear(): SharedPreferences.Editor { clearAll = true; edits.clear(); return this }
            override fun commit(): Boolean { apply(); return true }

            override fun apply() {
                if (clearAll) data.clear()
                val changedKeys = edits.keys.toList()
                for ((k, v) in edits) {
                    if (v == null) data.remove(k) else data[k] = v
                }
                changedKeys.forEach { key ->
                    listeners.forEach { it.onSharedPreferenceChanged(this@InMemorySharedPreferences, key) }
                }
            }
        }
    }

    private class TestAesEncryptionService : EncryptionService {
        override suspend fun encrypt(plaintext: ByteArray): Result<ByteArray> = Result.success(plaintext.copyOf())
        override suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray> = Result.success(ciphertext.copyOf())
        override suspend fun rotateKeys(): Result<Unit> = Result.success(Unit)
        override suspend fun validateKeyIntegrity(): Result<Boolean> = Result.success(true)
        override fun getSecurityProfileVersion(): Int = 1
        override suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit> = Result.success(Unit)
    }

    private lateinit var context: Context
    private lateinit var securityPreferences: SecurityPreferences
    private lateinit var db: VaultDatabase
    private val viewModelStores = mutableListOf<ViewModelStore>()

    private fun createAesKey(): SecretKey {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return SecretKeySpec(bytes, "AES")
    }

    private fun createSecurityPreferences(): SecurityPreferences {
        val key = createAesKey()
        return SecurityPreferences(
            prefs = InMemorySharedPreferences(),
            encryptor = { plain ->
                KeystoreHelper.encryptInternal(
                    plainText = plain,
                    base64Encode = { Base64.getEncoder().encodeToString(it) },
                    secretKeyProvider = { key }
                )
            },
            decryptor = { enc ->
                KeystoreHelper.decryptInternal(
                    encryptedBase64 = enc,
                    base64Decode = { Base64.getDecoder().decode(it) },
                    secretKeyProvider = { key }
                )
            }
        )
    }

    private fun <T : ViewModel> trackVm(vm: T): T {
        val store = ViewModelStore()
        store.put("vm", vm)
        viewModelStores.add(store)
        return vm
    }

    private fun createPasswordViewModel(dispatcher: kotlinx.coroutines.CoroutineDispatcher): PasswordVaultViewModel {
        val vaultDao = db.vaultDao()
        val encryptionService = TestAesEncryptionService()
        val storageService = StorageServiceImpl(context)
        val metadataService = MetadataServiceImpl(vaultDao)
        val integrityService = IntegrityServiceImpl(storageService, metadataService, encryptionService)
        val trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
        val auditLogService = AuditLogServiceImpl(db.auditLogDao())
        val storageRepository = StorageRepositoryImpl(
            metadataService = metadataService,
            storageService = storageService,
            encryptionService = encryptionService,
            integrityService = integrityService,
            trashService = trashService,
            auditLogService = auditLogService
        )
        val exportService = ExportServiceImpl(context, storageService, encryptionService, metadataService)
        return trackVm(
            PasswordVaultViewModel(
                vaultDao = vaultDao,
                storageRepository = storageRepository,
                encryptionService = encryptionService,
                storageService = storageService,
                metadataService = metadataService,
                trashService = trashService,
                auditLogService = auditLogService,
                exportService = exportService,
                ioDispatcher = dispatcher,
                securityPreferences = securityPreferences
            )
        )
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        securityPreferences = createSecurityPreferences()
        db = Room.inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        ClipboardSecurityManager.cancelPendingClear()
        viewModelStores.forEach { runCatching { it.clear() } }
        viewModelStores.clear()
        db.close()
    }

    @Test
    fun testAppThemeReachesThemeAndSyncsAcrossViewModels() {
        val settingsWriter = trackVm(SettingsViewModel(context, securityPreferences, null))
        val rootThemeObserver = trackVm(SettingsViewModel(context, securityPreferences, null))

        settingsWriter.saveAppTheme("DARK")
        assertEquals("DARK", settingsWriter.appTheme.value)
        assertEquals("DARK", rootThemeObserver.appTheme.value)
        assertTrue(SettingsViewModel.computeDarkTheme(rootThemeObserver.appTheme.value, systemDark = false))

        settingsWriter.saveAppTheme("LIGHT")
        assertEquals("LIGHT", rootThemeObserver.appTheme.value)
        assertFalse(SettingsViewModel.computeDarkTheme(rootThemeObserver.appTheme.value, systemDark = true))

        settingsWriter.saveAppTheme("SYSTEM")
        assertEquals("SYSTEM", rootThemeObserver.appTheme.value)
        assertTrue(SettingsViewModel.computeDarkTheme(rootThemeObserver.appTheme.value, systemDark = true))
        assertFalse(SettingsViewModel.computeDarkTheme(rootThemeObserver.appTheme.value, systemDark = false))
    }

    @Test
    fun testGridSizeClampingAndReactiveSync() {
        val settingsWriter = trackVm(SettingsViewModel(context, securityPreferences, null))
        val galleryObserver = trackVm(SettingsViewModel(context, securityPreferences, null))

        settingsWriter.saveGridSize(1)
        assertEquals(1, galleryObserver.gridSize.value)
        assertEquals(2, SettingsViewModel.computeColumnCount(galleryObserver.gridSize.value))

        settingsWriter.saveGridSize(4)
        assertEquals(4, galleryObserver.gridSize.value)
        assertEquals(4, SettingsViewModel.computeColumnCount(galleryObserver.gridSize.value))

        settingsWriter.saveGridSize(10)
        assertEquals(10, galleryObserver.gridSize.value)
        assertEquals(5, SettingsViewModel.computeColumnCount(galleryObserver.gridSize.value))
    }

    @Test
    fun testPasswordVaultCopyWithAutoClearUsesSavedTimeoutAndNever() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        val settingsVm = trackVm(SettingsViewModel(context, securityPreferences, null))
        val passwordVm = createPasswordViewModel(testDispatcher)
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        try {
            // 1. Custom 45s timeout (proves hardcoded 30s is no longer used)
            settingsVm.saveClipboardClearTimeout(45)
            assertEquals(45_000L, SettingsViewModel.computeClipboardDelayMs(securityPreferences.clipboardClearTimeoutSeconds))

            passwordVm.copyWithAutoClear(context, "Password", "AlphaSecret45")
            runCurrent()
            assertEquals("AlphaSecret45", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(passwordVm.userNotice.value?.contains("45s") == true)

            // After 31s (past old hardcoded 30s), clipboard must STILL hold the password
            advanceTimeBy(31_000L)
            runCurrent()
            assertEquals("AlphaSecret45", clipboard.primaryClip?.getItemAt(0)?.text?.toString())

            // After 15s more (46s total), clipboard is auto-cleared
            advanceTimeBy(15_000L)
            runCurrent()
            val after46s = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            assertTrue(after46s.isNullOrEmpty())

            // 2. Custom 0s ("Never") timeout -> does not auto-clear
            settingsVm.saveClipboardClearTimeout(0)
            assertEquals(0L, SettingsViewModel.computeClipboardDelayMs(securityPreferences.clipboardClearTimeoutSeconds))

            passwordVm.copyWithAutoClear(context, "Password", "PersistentNeverSecret")
            runCurrent()
            assertEquals("PersistentNeverSecret", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertEquals("Password copied to clipboard.", passwordVm.userNotice.value)

            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals("PersistentNeverSecret", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        } finally {
            ClipboardSecurityManager.cancelPendingClear()
            viewModelStores.forEach { runCatching { it.clear() } }
            viewModelStores.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun testRequirePinForSensitiveGatesRevealCopyExportAndSecuritySettings() {
        val settingsWriter = trackVm(SettingsViewModel(context, securityPreferences, null))
        val screenObserver = trackVm(SettingsViewModel(context, securityPreferences, null))

        val salt = PinHasher.generateSalt()
        val hash = PinHasher.hashPin("123456", salt)
        securityPreferences.pinSalt = salt
        securityPreferences.pinHash = hash

        settingsWriter.saveRequirePinForSensitive(true)
        assertTrue(screenObserver.requirePinForSensitive.value)

        // Unverified action is blocked when requirePinForSensitive is true
        assertFalse(
            SettingsViewModel.isSensitiveActionAllowed(
                requirePin = screenObserver.requirePinForSensitive.value,
                isPinVerified = false
            )
        )

        // Wrong PIN cannot unlock
        val wrongVerified = securityPreferences.verifyVaultPin("000000")
        assertFalse(wrongVerified)
        assertFalse(
            SettingsViewModel.isSensitiveActionAllowed(
                requirePin = screenObserver.requirePinForSensitive.value,
                isPinVerified = wrongVerified
            )
        )

        // Correct PIN unlocks reveal / copy / export / Settings > Security
        val correctVerified = securityPreferences.verifyVaultPin("123456")
        assertTrue(correctVerified)
        assertTrue(
            SettingsViewModel.isSensitiveActionAllowed(
                requirePin = screenObserver.requirePinForSensitive.value,
                isPinVerified = correctVerified
            )
        )

        // Toggling setting off syncs reactively and allows actions without re-prompting
        settingsWriter.saveRequirePinForSensitive(false)
        assertFalse(screenObserver.requirePinForSensitive.value)
        assertTrue(
            SettingsViewModel.isSensitiveActionAllowed(
                requirePin = screenObserver.requirePinForSensitive.value,
                isPinVerified = false
            )
        )
    }
}
