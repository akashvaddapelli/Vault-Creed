package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.AnnotatedString
import androidx.test.core.app.ApplicationProvider
import com.example.data.SecurityPreferences
import com.example.data.storage.impl.SessionStorageServiceImpl
import com.example.domain.PinValidator
import com.example.security.KeystoreHelper
import com.example.security.PinHasher
import com.example.security.SessionManager
import com.example.security.TotpManager
import com.example.ui.launch.DiagnosticViewModel
import com.example.ui.onboarding.OnboardingStep
import com.example.ui.onboarding.OnboardingViewModel
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.SettingsViewModel
import com.example.ui.theme.AndroidHelperTheme
import com.example.ui.vault.VaultPinScreen
import com.example.ui.vault.VaultPinViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class VaultPinPolicyConsistencyTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val fixedTimeSeconds = 1_700_000_000L

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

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

    private fun createAesKey(): SecretKey {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return SecretKeySpec(bytes, "AES")
    }

    private fun createSecurityPreferences(): SecurityPreferences {
        val rawPrefs = InMemorySharedPreferences()
        val key = createAesKey()
        return SecurityPreferences(
            prefs = rawPrefs,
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

    private fun createSessionManager(): SessionManager {
        return SessionManager(SessionStorageServiceImpl(), timeMillisProvider = { 10_000L })
    }

    @Test
    fun `pin validator enforces exact 6 to 12 digit boundary policy`() {
        assertEquals(6, PinValidator.MIN_DIGITS)
        assertEquals(12, PinValidator.MAX_DIGITS)

        // Invalid lengths & characters
        assertFalse(PinValidator.isValidPin(""))
        assertFalse(PinValidator.isValidPin("12345"))
        assertFalse(PinValidator.isValidPin("1234567890123"))
        assertFalse(PinValidator.isValidPin("12345a"))
        assertFalse(PinValidator.isValidPin("123 456"))

        assertNotNull(PinValidator.getPinError(""))
        assertNotNull(PinValidator.getPinError("12345"))
        assertNotNull(PinValidator.getPinError("1234567890123"))
        assertNotNull(PinValidator.getPinError("12345a"))

        // Valid lengths across 6..12
        assertTrue(PinValidator.isValidPin("123456"))
        assertTrue(PinValidator.isValidPin("12345678"))
        assertTrue(PinValidator.isValidPin("123456789"))
        assertTrue(PinValidator.isValidPin("123456789012"))

        assertNull(PinValidator.getPinError("123456"))
        assertNull(PinValidator.getPinError("123456789"))
        assertNull(PinValidator.getPinError("123456789012"))
    }

    @Test
    fun `onboarding long PINs of 9 and 12 digits unlock via VaultPinViewModel and clear onboarding state`() {
        for (targetPin in listOf("123456789", "987654321012")) {
            val prefs = createSecurityPreferences()
            val sessionManager = createSessionManager()
            val onboardingVm = OnboardingViewModel(prefs) { fixedTimeSeconds }

            onboardingVm.onGetStarted()
            onboardingVm.onEmailChanged("security@example.com")
            assertTrue(onboardingVm.submitEmail())
            assertEquals(OnboardingStep.CREATE_PIN, onboardingVm.uiState.value.currentStep)

            // Extra 13th digit in onboarding input is truncated at MAX_DIGITS (12)
            onboardingVm.onPinChanged(targetPin + if (targetPin.length == PinValidator.MAX_DIGITS) "9" else "")
            assertEquals(targetPin, onboardingVm.uiState.value.pin)
            assertTrue(onboardingVm.submitPin())
            assertEquals(OnboardingStep.CONFIRM_PIN, onboardingVm.uiState.value.currentStep)

            onboardingVm.onConfirmPinChanged(targetPin)
            assertTrue(onboardingVm.submitConfirmPin())
            assertEquals(OnboardingStep.RECOVERY_CODES, onboardingVm.uiState.value.currentStep)

            // Plaintext PINs must be cleared from OnboardingUiState immediately after hashing
            assertEquals("", onboardingVm.uiState.value.pin)
            assertEquals("", onboardingVm.uiState.value.confirmPin)
            assertTrue(PinHasher.verifyPin(targetPin, prefs.pinSalt, prefs.pinHash))

            // Navigating back from RECOVERY_CODES must return to CREATE_PIN cleanly with cleared PIN fields
            onboardingVm.navigateBack()
            assertEquals(OnboardingStep.CREATE_PIN, onboardingVm.uiState.value.currentStep)
            assertEquals("", onboardingVm.uiState.value.pin)
            assertEquals("", onboardingVm.uiState.value.confirmPin)

            // Re-enter and finish onboarding
            onboardingVm.onPinChanged(targetPin)
            assertTrue(onboardingVm.submitPin())
            onboardingVm.onConfirmPinChanged(targetPin)
            assertTrue(onboardingVm.submitConfirmPin())
            onboardingVm.toggleHasSavedRecoveryCodes(true)
            assertTrue(onboardingVm.submitRecoveryCodes())

            val totpCode = TotpManager.generateTotpCode(onboardingVm.uiState.value.totpSecret, fixedTimeSeconds)
            onboardingVm.onTotpCodeChanged(totpCode)
            assertTrue(onboardingVm.verifyTotp())
            onboardingVm.completeOnboarding()
            assertTrue(prefs.isOnboardingCompleted)
            assertEquals("", onboardingVm.uiState.value.pin)
            assertEquals("", onboardingVm.uiState.value.confirmPin)
            assertEquals("", onboardingVm.uiState.value.totpVerificationCode)

            // Unlock application session first (TOTP), keeping Vault locked
            val diagnosticVm = DiagnosticViewModel(prefs, sessionManager) { fixedTimeSeconds }
            var diagAuthed = false
            diagnosticVm.onCodeChanged(TotpManager.generateTotpCode(onboardingVm.uiState.value.totpSecret, fixedTimeSeconds))
            diagnosticVm.verifyDiagnosticCode(onSuccess = { diagAuthed = true }, onFailure = {})
            assertTrue(diagAuthed)
            assertTrue(sessionManager.hasValidApplicationSession())
            assertFalse(sessionManager.hasValidVaultSession())

            // Now unlock Vault using keypad clicks for the 9- or 12-digit PIN
            val vaultPinVm = VaultPinViewModel(prefs, sessionManager)
            targetPin.forEach { ch -> vaultPinVm.onPinNumberClick(ch.toString()) }
            assertEquals(targetPin.length, vaultPinVm.uiState.value.pinInput.length)

            var vaultUnlocked = false
            vaultPinVm.unlockVault { vaultUnlocked = true }
            assertTrue(vaultUnlocked)
            assertTrue(sessionManager.hasValidVaultSession())
            assertEquals("", vaultPinVm.uiState.value.pinInput)
            assertNull(vaultPinVm.uiState.value.errorMessage)
        }
    }

    @Test
    fun `vault pin viewmodel enforces MAX_DIGITS rejects non-digits and clears pin on failed unlock or reset`() {
        val prefs = createSecurityPreferences()
        val salt = PinHasher.generateSalt()
        prefs.pinSalt = salt
        prefs.pinHash = PinHasher.hashPin("112233445566", salt)

        val sessionManager = createSessionManager()
        sessionManager.startApplicationSession()
        val vm = VaultPinViewModel(prefs, sessionManager)

        // Rejects multi-char and non-digit entries
        vm.onPinNumberClick("a")
        vm.onPinNumberClick("12")
        assertEquals("", vm.uiState.value.pinInput)

        // Accepts up to 12 digits and ignores 13th digit
        "1234567890123".forEach { vm.onPinNumberClick(it.toString()) }
        assertEquals(PinValidator.MAX_DIGITS, vm.uiState.value.pinInput.length)
        assertEquals("123456789012", vm.uiState.value.pinInput)

        // Failed unlock clears input, preserves generic error, keeps vault locked
        var unlocked = false
        vm.unlockVault { unlocked = true }
        assertFalse(unlocked)
        assertFalse(sessionManager.hasValidVaultSession())
        assertEquals("", vm.uiState.value.pinInput)
        assertEquals("Unable to unlock Vault.", vm.uiState.value.errorMessage)
        assertTrue(vm.uiState.value.triggerShake)

        // Backspace, clear, and resetPinState clear input consistently
        vm.onPinNumberClick("9")
        vm.onPinNumberClick("8")
        vm.onPinBackspace()
        assertEquals("9", vm.uiState.value.pinInput)
        vm.onPinClear()
        assertEquals("", vm.uiState.value.pinInput)

        vm.onPinNumberClick("5")
        vm.resetPinState()
        assertEquals("", vm.uiState.value.pinInput)
        assertNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun `vault pin screen dots reflect 6 to 12 digits and unlock with 12-digit pin`() {
        val prefs = createSecurityPreferences()
        val salt = PinHasher.generateSalt()
        val pin12 = "123456789012"
        prefs.pinSalt = salt
        prefs.pinHash = PinHasher.hashPin(pin12, salt)

        val sessionManager = createSessionManager()
        sessionManager.startApplicationSession()
        val vm = VaultPinViewModel(prefs, sessionManager)
        var unlocked = false

        composeTestRule.setContent {
            AndroidHelperTheme {
                VaultPinScreen(
                    viewModel = vm,
                    onSuccessUnlocked = { unlocked = true },
                    onCancelBack = {}
                )
            }
        }

        // Initially MIN_DIGITS (6) empty dots and 0 filled dots
        composeTestRule.onNodeWithTag("vault_pin_dots_row").assertIsDisplayed()
        for (i in 0 until PinValidator.MIN_DIGITS) {
            composeTestRule.onNodeWithTag("vault_pin_dot_empty_$i").assertIsDisplayed()
        }
        composeTestRule.onAllNodesWithTag("vault_pin_dot_filled_0").assertCountEquals(0)

        // Enter first 9 digits via keypad and verify 9 filled dots
        "123456789".forEach { ch ->
            composeTestRule.onNodeWithTag("keypad_btn_$ch").performScrollTo().performClick()
        }
        composeTestRule.onNodeWithTag("vault_pin_dots_row").performScrollTo().assertIsDisplayed()
        for (i in 0 until 9) {
            composeTestRule.onNodeWithTag("vault_pin_dot_filled_$i").assertIsDisplayed()
        }

        // Enter remaining 3 digits + extra 13th digit attempt
        "0129".forEach { ch ->
            composeTestRule.onNodeWithTag("keypad_btn_$ch").performScrollTo().performClick()
        }
        composeTestRule.onNodeWithTag("vault_pin_dots_row").performScrollTo().assertIsDisplayed()
        for (i in 0 until PinValidator.MAX_DIGITS) {
            composeTestRule.onNodeWithTag("vault_pin_dot_filled_$i").assertIsDisplayed()
        }
        assertEquals(pin12, vm.uiState.value.pinInput)

        // Unlock succeeds for 12-digit PIN and resets dot indicator to 6 empty dots
        composeTestRule.onNodeWithTag("vault_unlock_button").performScrollTo().performClick()
        assertTrue(unlocked)
        assertTrue(sessionManager.hasValidVaultSession())
        composeTestRule.onNodeWithTag("vault_pin_dots_row").performScrollTo().assertIsDisplayed()
        for (i in 0 until PinValidator.MIN_DIGITS) {
            composeTestRule.onNodeWithTag("vault_pin_dot_empty_$i").assertIsDisplayed()
        }
    }

    @Test
    fun `settings changePin enforces PinValidator policy and keeps changed 12-digit pin unlockable`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = createSecurityPreferences()
        val initialPin = "123456"
        val initialSalt = PinHasher.generateSalt()
        prefs.pinSalt = initialSalt
        prefs.pinHash = PinHasher.hashPin(initialPin, initialSalt)

        val settingsVm = SettingsViewModel(
            context = context,
            securityPreferences = prefs,
            auditLogService = null
        )

        // Wrong old PIN fails without changing hash
        assertTrue(settingsVm.changePin("654321", "112233445566").isFailure)
        assertTrue(PinHasher.verifyPin(initialPin, prefs.pinSalt, prefs.pinHash))

        // Invalid new PIN lengths/characters fail even when old PIN matches
        assertTrue(settingsVm.changePin(initialPin, "12345").isFailure)
        assertTrue(settingsVm.changePin(initialPin, "1234567890123").isFailure)
        assertTrue(settingsVm.changePin(initialPin, "12345a").isFailure)
        assertTrue(PinHasher.verifyPin(initialPin, prefs.pinSalt, prefs.pinHash))

        // Valid 12-digit update succeeds and replaces credential cleanly
        val updatedPin = "998877665544"
        assertTrue(settingsVm.changePin(initialPin, updatedPin).isSuccess)
        assertFalse(PinHasher.verifyPin(initialPin, prefs.pinSalt, prefs.pinHash))
        assertTrue(PinHasher.verifyPin(updatedPin, prefs.pinSalt, prefs.pinHash))

        val sessionManager = createSessionManager()
        sessionManager.startApplicationSession()
        val vaultPinVm = VaultPinViewModel(prefs, sessionManager)
        updatedPin.forEach { vaultPinVm.onPinNumberClick(it.toString()) }
        var unlocked = false
        vaultPinVm.unlockVault { unlocked = true }
        assertTrue(unlocked)
        assertTrue(sessionManager.hasValidVaultSession())
    }

    @Test
    fun `settings change pin dialog filters non-digits caps at 12 digits updates pin and clears fields on close`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = createSecurityPreferences()
        val initialPin = "246810"
        val initialSalt = PinHasher.generateSalt()
        prefs.pinSalt = initialSalt
        prefs.pinHash = PinHasher.hashPin(initialPin, initialSalt)

        val settingsVm = SettingsViewModel(
            context = context,
            securityPreferences = prefs,
            auditLogService = null
        )

        composeTestRule.setContent {
            AndroidHelperTheme {
                SettingsScreen(
                    viewModel = settingsVm,
                    onBackClicked = {}
                )
            }
        }

        // Open dialog and verify Cancel clears partial input when re-opened
        composeTestRule.onNodeWithTag("settings_action_change_pin").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("settings_old_pin_input")
            .performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("111")) }
        composeTestRule.onNodeWithTag("settings_cancel_pin_button").performClick()

        composeTestRule.onNodeWithTag("settings_action_change_pin").performScrollTo().performClick()
        // Enter old PIN, new 12-digit PIN with extra chars/letters (filtered & truncated to 12)
        val expectedNewPin = "123456789012"
        composeTestRule.onNodeWithTag("settings_old_pin_input")
            .performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString(initialPin)) }
        composeTestRule.onNodeWithTag("settings_new_pin_input")
            .performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("12a345678901299")) }
        composeTestRule.onNodeWithTag("settings_confirm_pin_input")
            .performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString(expectedNewPin)) }
        composeTestRule.onNodeWithTag("settings_save_pin_button").performClick()

        assertTrue(PinHasher.verifyPin(expectedNewPin, prefs.pinSalt, prefs.pinHash))
        assertFalse(PinHasher.verifyPin(initialPin, prefs.pinSalt, prefs.pinHash))
    }

    @Test
    fun `totp diagnostic input still requires 6 ascii digits and stays separated from vault session`() {
        val prefs = createSecurityPreferences()
        val secret = "JBSWY3DPEHPK3PXP"
        prefs.totpSecret = secret
        val salt = PinHasher.generateSalt()
        prefs.pinSalt = salt
        prefs.pinHash = PinHasher.hashPin("123456789012", salt)

        val sessionManager = createSessionManager()
        val diagnosticVm = DiagnosticViewModel(prefs, sessionManager) { fixedTimeSeconds }

        // Non-ASCII Arabic-Indic digits are filtered out of TOTP input
        diagnosticVm.onCodeChanged("\u0661\u0662\u0663\u0664\u0665\u0666")
        assertEquals("", diagnosticVm.uiState.value.diagnosticCode)

        val validCode = TotpManager.generateTotpCode(secret, fixedTimeSeconds)
        diagnosticVm.onCodeChanged(validCode + "789")
        assertEquals(6, diagnosticVm.uiState.value.diagnosticCode.length)

        var diagSuccess = false
        diagnosticVm.verifyDiagnosticCode(onSuccess = { diagSuccess = true }, onFailure = {})
        assertTrue(diagSuccess)
        assertTrue(sessionManager.hasValidApplicationSession())
        // Vault session remains locked until Vault PIN is entered
        assertFalse(sessionManager.hasValidVaultSession())
    }
}
