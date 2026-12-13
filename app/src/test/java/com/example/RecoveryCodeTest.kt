package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.storage.contract.AuditLogService
import com.example.data.storage.contract.SessionStorageService
import com.example.data.storage.impl.SessionStorageServiceImpl
import com.example.data.storage.model.AuditEventType
import com.example.data.storage.model.AuditLog
import com.example.data.storage.model.AuditLogSeverity
import com.example.security.KeystoreHelper
import com.example.security.PinHasher
import com.example.security.RecoveryCodeManager
import com.example.security.SessionManager
import com.example.security.TotpManager
import com.example.ui.launch.DiagnosticViewModel
import com.example.ui.settings.SettingsViewModel
import com.example.ui.vault.ForgotPinStep
import com.example.ui.vault.VaultPinViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RecoveryCodeTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var context: Context

    private class InMemorySharedPreferences : SharedPreferences {
        val data = mutableMapOf<String, Any?>()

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
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearRequested = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearRequested) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }

    private class FakeAuditLogService : AuditLogService {
        val loggedEvents = java.util.Collections.synchronizedList(mutableListOf<AuditLog>())
        private val eventLatches = mutableListOf<Pair<AuditEventType, java.util.concurrent.CountDownLatch>>()

        fun expectEvent(type: AuditEventType): java.util.concurrent.CountDownLatch {
            val latch = java.util.concurrent.CountDownLatch(1)
            synchronized(eventLatches) {
                if (loggedEvents.any { it.eventType == type }) {
                    latch.countDown()
                } else {
                    eventLatches.add(type to latch)
                }
            }
            return latch
        }

        override suspend fun logEvent(
            eventType: AuditEventType,
            description: String,
            severity: AuditLogSeverity,
            actorId: String,
            metadataJson: String?
        ): Result<Unit> {
            loggedEvents.add(
                AuditLog(
                    id = UUID.randomUUID().toString(),
                    timestamp = System.currentTimeMillis(),
                    eventType = eventType,
                    description = description,
                    actorId = actorId,
                    severity = severity,
                    metadataJson = metadataJson
                )
            )
            synchronized(eventLatches) {
                eventLatches.filter { it.first == eventType }.forEach { it.second.countDown() }
            }
            return Result.success(Unit)
        }

        override fun observeLogs(limit: Int): Flow<List<AuditLog>> = flowOf(loggedEvents.toList())
        override suspend fun purgeLogsOlderThan(days: Int): Result<Int> = Result.success(0)
    }

    private val fakeEncryptor: (String) -> String = { "ENC:$it" }
    private val fakeDecryptor: (String) -> KeystoreHelper.DecryptionResult = { enc ->
        if (enc.startsWith("ENC:")) {
            KeystoreHelper.DecryptionResult.Success(enc.removePrefix("ENC:"))
        } else {
            KeystoreHelper.DecryptionResult.Failure.DecryptionFailed
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun testHashOnlyStorageAndMigrationOfOldPlainCodes() {
        val rawPrefs = InMemorySharedPreferences()
        // Pre-populate with legacy plain codes encrypted under KEY_RECOVERY_CODES_ENC
        val legacyPlainCodes = "ABCD-1234-EFGH,IJKL-5678-MNOP,QRST-9012-UVWX"
        rawPrefs.data["recovery_codes_enc"] = "ENC:$legacyPlainCodes"

        val prefs = SecurityPreferences(
            prefs = rawPrefs,
            encryptor = fakeEncryptor,
            decryptor = fakeDecryptor
        )

        // Verify legacy plain key is wiped completely
        assertNull("Legacy plaintext key must be deleted", rawPrefs.getString("recovery_codes_enc", null))

        // Verify plain codes are never returned
        assertTrue("getRecoveryCodes() must return empty", prefs.getRecoveryCodes().isEmpty())

        // Verify hashes are stored
        val hashes = prefs.getHashedRecoveryCodes()
        assertEquals("Must migrate all 3 codes into hashes", 3, hashes.size)

        // Each hash must be salt:hash (PBKDF2)
        for (entry in hashes) {
            val parts = entry.split(":")
            assertEquals("Hash must be salt:hash format", 2, parts.size)
            assertTrue("Salt must not be blank", parts[0].isNotBlank())
            assertTrue("Hash must not be blank", parts[1].isNotBlank())
        }

        // Verify plain codes do not appear in any raw pref values
        val allStoredStrings = rawPrefs.getAll().values.filterIsInstance<String>()
        for (stored in allStoredStrings) {
            assertFalse("Plain code must not appear in stored preferences", stored.contains("ABCD-1234-EFGH"))
            assertFalse("Plain code must not appear in stored preferences", stored.contains("IJKL-5678-MNOP"))
            assertFalse("Plain code must not appear in stored preferences", stored.contains("QRST-9012-UVWX"))
        }

        // Verify a migrated code validates correctly
        assertTrue(prefs.verifyAndConsumeRecoveryCode("ABCD-1234-EFGH"))
        assertEquals("Consumed code must reduce stored hashes", 2, prefs.getHashedRecoveryCodes().size)
    }

    @Test
    fun testForgotPinSuccessAndWrongCode() {
        val rawPrefs = InMemorySharedPreferences()
        val prefs = SecurityPreferences(
            prefs = rawPrefs,
            encryptor = fakeEncryptor,
            decryptor = fakeDecryptor
        )

        // Set initial PIN "123456"
        val initialSalt = PinHasher.generateSalt()
        prefs.pinSalt = initialSalt
        prefs.pinHash = PinHasher.hashPin("123456", initialSalt)

        // Save recovery code "RECO-1234-CODE"
        prefs.saveRecoveryCodes(listOf("RECO-1234-CODE"))

        val sessionStorage = SessionStorageServiceImpl()
        val sessionManager = SessionManager(sessionStorage)
        sessionManager.startApplicationSession()
        val fakeAuditService = FakeAuditLogService()

        val viewModel = VaultPinViewModel(
            securityPreferences = prefs,
            sessionManager = sessionManager,
            auditLogService = fakeAuditService
        )

        // Open Forgot PIN flow
        viewModel.onForgotPinClicked()
        val state1 = viewModel.uiState.value
        assertTrue("Forgot PIN dialog must be open", state1.showForgotPinDialog)
        assertEquals(ForgotPinStep.ENTER_RECOVERY_CODE, state1.forgotPinStep)

        // Attempt with wrong code
        viewModel.onRecoveryCodeInputChanged("WRNG-9999-CODE")
        viewModel.verifyRecoveryCodeForPinReset()

        val stateWrong = viewModel.uiState.value
        assertEquals("Invalid recovery code.", stateWrong.forgotPinError)
        assertTrue("Must engage lockout on failed attempt", stateWrong.isLockedOut)
        assertTrue("Prefs must reflect lockout", prefs.isLockedOut())

        // Clear lockout for testing next attempt
        prefs.lastFailedAttemptTimestamp = 0L
        viewModel.checkLockoutStatus()

        // Attempt with valid recovery code
        viewModel.onRecoveryCodeInputChanged("RECO-1234-CODE")
        viewModel.verifyRecoveryCodeForPinReset()

        val stateValid = viewModel.uiState.value
        assertNull(stateValid.forgotPinError)
        assertEquals(ForgotPinStep.SET_NEW_PIN, stateValid.forgotPinStep)

        // Submit new PIN "987654"
        viewModel.onNewPinInputChanged("987654")
        viewModel.onConfirmPinInputChanged("987654")

        var unlocked = false
        viewModel.submitNewPinFromRecovery {
            unlocked = true
        }

        assertTrue("Unlocked callback must be invoked", unlocked)
        assertFalse("Dialog must close", viewModel.uiState.value.showForgotPinDialog)
        assertTrue("Vault session must be active", sessionManager.isVaultSessionActive.value)

        // Verify new PIN is saved and active, old PIN fails
        assertTrue(PinHasher.verifyPin("987654", prefs.pinSalt, prefs.pinHash))
        assertFalse(PinHasher.verifyPin("123456", prefs.pinSalt, prefs.pinHash))
    }

    @Test
    fun testAuthenticatorResetViaDiagnosticBox() {
        val rawPrefs = InMemorySharedPreferences()
        val prefs = SecurityPreferences(
            prefs = rawPrefs,
            encryptor = fakeEncryptor,
            decryptor = fakeDecryptor
        )

        val oldSecret = TotpManager.generateSecretKey()
        prefs.totpSecret = oldSecret
        prefs.saveRecoveryCodes(listOf("AUTH-RECO-VERY"))

        val sessionStorage = SessionStorageServiceImpl()
        val sessionManager = SessionManager(sessionStorage)
        val fakeAuditService = FakeAuditLogService()

        val diagnosticViewModel = DiagnosticViewModel(
            securityPreferences = prefs,
            sessionManager = sessionManager,
            auditLogService = fakeAuditService
        )

        var recoveryAccepted = false
        var normalSuccess = false
        var failure = false

        // User enters recovery code into diagnostic validation code box
        diagnosticViewModel.verifyDiagnosticCode(
            enteredCode = "AUTH-RECO-VERY",
            onSuccess = { normalSuccess = true },
            onRecoveryAccepted = { recoveryAccepted = true },
            onFailure = { failure = true }
        )

        assertTrue("Recovery code must be accepted", recoveryAccepted)
        assertFalse("Normal auth success must not be invoked", normalSuccess)
        assertFalse("Failure must not be invoked", failure)

        // Verify recovery code was consumed immediately
        assertFalse("Recovery code cannot be used again", prefs.verifyAndConsumeRecoveryCode("AUTH-RECO-VERY"))

        // Simulate ResetAuthenticator flow: generate and save new secret
        val newSecret = TotpManager.generateSecretKey()
        prefs.totpSecret = newSecret
        prefs.isTotpVerified = true
        sessionManager.startApplicationSession()

        assertEquals("New TOTP secret must be stored", newSecret, prefs.totpSecret)
        assertTrue("App session must be active", sessionManager.isApplicationSessionActive.value)
    }

    @Test
    fun testWrongValueInDiagnosticBoxClosesAndLocks() {
        val rawPrefs = InMemorySharedPreferences()
        val prefs = SecurityPreferences(
            prefs = rawPrefs,
            encryptor = fakeEncryptor,
            decryptor = fakeDecryptor
        )

        prefs.totpSecret = TotpManager.generateSecretKey()
        prefs.saveRecoveryCodes(listOf("GOOD-CODE-1234"))

        val sessionStorage = SessionStorageServiceImpl()
        val sessionManager = SessionManager(sessionStorage)

        val diagnosticViewModel = DiagnosticViewModel(
            securityPreferences = prefs,
            sessionManager = sessionManager
        )

        var recoveryAccepted = false
        var normalSuccess = false
        var failure = false

        // Enter wrong recovery format code
        diagnosticViewModel.verifyDiagnosticCode(
            enteredCode = "WRNG-CODE-9999",
            onSuccess = { normalSuccess = true },
            onRecoveryAccepted = { recoveryAccepted = true },
            onFailure = { failure = true }
        )

        assertTrue("Failure callback must be called", failure)
        assertFalse("Recovery must not be accepted", recoveryAccepted)
        assertFalse("Success must not be called", normalSuccess)
        assertTrue("App must be locked out for 30s", prefs.isLockedOut())
    }

    @Test
    fun testSingleUseBehavior() {
        val rawPrefs = InMemorySharedPreferences()
        val prefs = SecurityPreferences(
            prefs = rawPrefs,
            encryptor = fakeEncryptor,
            decryptor = fakeDecryptor
        )

        val codeA = "CODE-AAAA-1111"
        val codeB = "CODE-BBBB-2222"
        prefs.saveRecoveryCodes(listOf(codeA, codeB))

        assertEquals("Should have 2 stored hashes", 2, prefs.getHashedRecoveryCodes().size)

        // First verification of Code A succeeds
        assertTrue("First verification of Code A must succeed", prefs.verifyAndConsumeRecoveryCode(codeA))
        assertEquals("1 hash should remain", 1, prefs.getHashedRecoveryCodes().size)

        // Second verification of Code A fails (single use)
        assertFalse("Second verification of Code A must fail", prefs.verifyAndConsumeRecoveryCode(codeA))

        // First verification of Code B succeeds
        assertTrue("First verification of Code B must succeed", prefs.verifyAndConsumeRecoveryCode(codeB))
        assertEquals("0 hashes should remain", 0, prefs.getHashedRecoveryCodes().size)

        // Second verification of Code B fails
        assertFalse("Second verification of Code B must fail", prefs.verifyAndConsumeRecoveryCode(codeB))
    }

    @Test
    fun testRegenerateNeedsPinAndOldCodesFailAfter() {
        val rawPrefs = InMemorySharedPreferences()
        val prefs = SecurityPreferences(
            prefs = rawPrefs,
            encryptor = fakeEncryptor,
            decryptor = fakeDecryptor
        )

        val pin = "123456"
        val salt = PinHasher.generateSalt()
        prefs.pinSalt = salt
        prefs.pinHash = PinHasher.hashPin(pin, salt)

        val oldCodes = listOf("OLD1-1111-AAAA", "OLD2-2222-BBBB")
        prefs.saveRecoveryCodes(oldCodes)

        val fakeAuditService = FakeAuditLogService()
        val settingsViewModel = SettingsViewModel(
            context = context,
            securityPreferences = prefs,
            auditLogService = fakeAuditService
        )

        // Attempt regeneration with wrong PIN
        val failedResult = settingsViewModel.regenerateRecoveryCodes("wrong_pin")
        assertTrue("Regeneration with wrong PIN must fail", failedResult.isFailure)

        // Old codes must still be valid
        assertTrue("Old code must still work after failed attempt", prefs.verifyAndConsumeRecoveryCode("OLD1-1111-AAAA"))

        // Regenerate with correct PIN
        val successResult = settingsViewModel.regenerateRecoveryCodes("123456")
        assertTrue("Regeneration with correct PIN must succeed", successResult.isSuccess)

        val newCodes = successResult.getOrThrow()
        assertEquals("Must generate 5 new codes", 5, newCodes.size)

        for (code in newCodes) {
            assertTrue("New code must have canonical format", RecoveryCodeManager.isValidFormat(code))
        }

        // Old codes must now fail
        assertFalse("Old code OLD2 must now be invalidated", prefs.verifyAndConsumeRecoveryCode("OLD2-2222-BBBB"))

        // New codes must succeed
        assertTrue("New code must verify and consume", prefs.verifyAndConsumeRecoveryCode(newCodes[0]))
        assertEquals("4 hashes must remain", 4, prefs.getHashedRecoveryCodes().size)
    }

    @Test
    fun testNoCodeTextInAuditLogs() {
        val rawPrefs = InMemorySharedPreferences()
        val prefs = SecurityPreferences(
            prefs = rawPrefs,
            encryptor = fakeEncryptor,
            decryptor = fakeDecryptor
        )

        val pin = "123456"
        val salt = PinHasher.generateSalt()
        prefs.pinSalt = salt
        prefs.pinHash = PinHasher.hashPin(pin, salt)

        val testCode = "AUDI-TSEC-CODE"
        prefs.saveRecoveryCodes(listOf(testCode))

        val fakeAuditService = FakeAuditLogService()
        val sessionStorage = SessionStorageServiceImpl()
        val sessionManager = SessionManager(sessionStorage)

        // 1. Trigger recovery code usage via DiagnosticViewModel
        val diagnosticViewModel = DiagnosticViewModel(
            securityPreferences = prefs,
            sessionManager = sessionManager,
            auditLogService = fakeAuditService
        )

        val usageLatch = fakeAuditService.expectEvent(AuditEventType.RECOVERY_CODE_USAGE)
        diagnosticViewModel.verifyDiagnosticCode(
            enteredCode = testCode,
            onSuccess = {},
            onRecoveryAccepted = {},
            onFailure = {}
        )
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(
            "Timed out waiting for RECOVERY_CODE_USAGE audit event",
            usageLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        )

        // 2. Trigger recovery code regeneration via SettingsViewModel
        val settingsViewModel = SettingsViewModel(
            context = context,
            securityPreferences = prefs,
            auditLogService = fakeAuditService
        )

        val regenLatch = fakeAuditService.expectEvent(AuditEventType.RECOVERY_CODES_REGENERATED)
        val regenResult = settingsViewModel.regenerateRecoveryCodes(pin)
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(regenResult.isSuccess)
        val generatedNewCodes = regenResult.getOrThrow()
        assertTrue(
            "Timed out waiting for RECOVERY_CODES_REGENERATED audit event",
            regenLatch.await(2, java.util.concurrent.TimeUnit.SECONDS)
        )

        // 3. Inspect all logged audit events
        val events = fakeAuditService.loggedEvents.toList()
        assertTrue("Events must be logged", events.isNotEmpty())

        val usageEvents = events.filter { it.eventType == AuditEventType.RECOVERY_CODE_USAGE }
        val regenEvents = events.filter { it.eventType == AuditEventType.RECOVERY_CODES_REGENERATED }

        assertTrue("Must have logged RECOVERY_CODE_USAGE", usageEvents.isNotEmpty())
        assertTrue("Must have logged RECOVERY_CODES_REGENERATED", regenEvents.isNotEmpty())

        // Ensure NO recovery code text appears anywhere in description or metadataJson
        val allCodesToScan = listOf(testCode) + generatedNewCodes
        for (event in events) {
            val description = event.description
            val metadata = event.metadataJson ?: ""

            for (secret in allCodesToScan) {
                val rawNoHyphens = secret.replace("-", "")
                assertFalse(
                    "Audit description must not leak recovery code '$secret'",
                    description.contains(secret) || description.contains(rawNoHyphens)
                )
                assertFalse(
                    "Audit metadata must not leak recovery code '$secret'",
                    metadata.contains(secret) || metadata.contains(rawNoHyphens)
                )
            }
        }
    }
}
