package com.example

import android.content.SharedPreferences
import com.example.data.SecurityPreferences
import com.example.security.KeystoreHelper
import com.example.security.TotpManager
import com.example.ui.launch.DiagnosticViewModel
import com.example.ui.onboarding.OnboardingViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

class DiagnosticAuthenticationTest {

    private val fixedTimeSeconds = 1_234_567_890L
    private val validSecret = "JBSWY3DPEHPK3PXP"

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

        fun putRawString(key: String, value: String) {
            data[key] = value
        }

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

    private fun createSecurityPreferences(
        rawPrefs: InMemorySharedPreferences = InMemorySharedPreferences(),
        key: SecretKey = createAesKey()
    ): Pair<SecurityPreferences, InMemorySharedPreferences> {
        val prefs = SecurityPreferences(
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
        return prefs to rawPrefs
    }

    private fun verifyDiagnostic(
        viewModel: DiagnosticViewModel,
        code: String,
        useUiInput: Boolean = true
    ): Pair<Boolean, Boolean> {
        var successCalled = false
        var failureCalled = false
        if (useUiInput) {
            viewModel.onCodeChanged(code)
            viewModel.verifyDiagnosticCode(
                onSuccess = { successCalled = true },
                onFailure = { failureCalled = true }
            )
        } else {
            viewModel.verifyDiagnosticCode(
                enteredCode = code,
                onSuccess = { successCalled = true },
                onFailure = { failureCalled = true }
            )
        }
        return successCalled to failureCalled
    }

    @Test
    fun `missing encrypted secret rejects authentication even with 000000`() {
        val (prefs, _) = createSecurityPreferences()
        val vm = DiagnosticViewModel(prefs) { fixedTimeSeconds }

        val (success, failure) = verifyDiagnostic(vm, "000000")
        assertFalse(success)
        assertTrue(failure)
        assertFalse(vm.uiState.value.isAuthenticated)
        assertNotNull(vm.uiState.value.errorMessage)
        assertTrue(prefs.lastFailedAttemptTimestamp > 0L)
    }

    @Test
    fun `empty TOTP secret stored in preferences rejects authentication`() {
        val (prefs, _) = createSecurityPreferences()
        prefs.totpSecret = ""
        val vm = DiagnosticViewModel(prefs) { fixedTimeSeconds }

        val (success, failure) = verifyDiagnostic(vm, "000000")
        assertFalse(success)
        assertTrue(failure)
        assertFalse(vm.uiState.value.isAuthenticated)
        assertNotNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun `corrupted ciphertext rejects authentication even with 000000`() {
        val (prefs, rawPrefs) = createSecurityPreferences()
        prefs.totpSecret = validSecret
        val validEncrypted = rawPrefs.getString("totp_secret_enc", "")!!
        val bytes = Base64.getDecoder().decode(validEncrypted)
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        val corruptedEncrypted = Base64.getEncoder().encodeToString(bytes)
        rawPrefs.putRawString("totp_secret_enc", corruptedEncrypted)

        val vm = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (success, failure) = verifyDiagnostic(vm, "000000")
        assertFalse(success)
        assertTrue(failure)
        assertFalse(vm.uiState.value.isAuthenticated)
        val err = vm.uiState.value.errorMessage
        assertNotNull(err)
        assertFalse(err!!.contains(validSecret))
        assertFalse(err.contains(corruptedEncrypted))
    }

    @Test
    fun `encrypted invalid Base32 secret rejects authentication`() {
        val (prefs, _) = createSecurityPreferences()
        val invalidBase32 = "INVALID!0189SECRET"
        prefs.totpSecret = invalidBase32

        val vm = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (success, failure) = verifyDiagnostic(vm, "000000")
        assertFalse(success)
        assertTrue(failure)
        assertFalse(vm.uiState.value.isAuthenticated)
        val err = vm.uiState.value.errorMessage
        assertNotNull(err)
        assertFalse(err!!.contains(invalidBase32))
    }

    @Test
    fun `encrypted malformed or short Base32 secret rejects authentication`() {
        val (prefs, _) = createSecurityPreferences()
        prefs.totpSecret = "JBSWY3DP" // insufficient 5-byte secret

        val vm = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (success, failure) = verifyDiagnostic(vm, "000000")
        assertFalse(success)
        assertTrue(failure)
        assertFalse(vm.uiState.value.isAuthenticated)
        assertNotNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun `valid encrypted secret and valid current code authenticates and clears code`() {
        val (prefs, _) = createSecurityPreferences()
        prefs.totpSecret = validSecret
        val code = TotpManager.generateTotpCode(validSecret, fixedTimeSeconds)

        val vm = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (success, failure) = verifyDiagnostic(vm, code)
        assertTrue(success)
        assertFalse(failure)
        assertTrue(vm.uiState.value.isAuthenticated)
        assertEquals("", vm.uiState.value.diagnosticCode)
        assertEquals(null, vm.uiState.value.errorMessage)
    }

    @Test
    fun `valid encrypted secret and incorrect code is rejected`() {
        val (prefs, _) = createSecurityPreferences()
        prefs.totpSecret = validSecret
        val code = TotpManager.generateTotpCode(validSecret, fixedTimeSeconds)
        val wrongCode = if (code == "123456") "654321" else "123456"

        val vm = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (success, failure) = verifyDiagnostic(vm, wrongCode)
        assertFalse(success)
        assertTrue(failure)
        assertFalse(vm.uiState.value.isAuthenticated)
        assertNotNull(vm.uiState.value.errorMessage)
    }

    @Test
    fun `valid encrypted secret accepts previous and next time windows`() {
        val (prefs, _) = createSecurityPreferences()
        prefs.totpSecret = validSecret

        val prevCode = TotpManager.generateTotpCode(validSecret, fixedTimeSeconds - 30L)
        val prevVm = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (prevSuccess, prevFailure) = verifyDiagnostic(prevVm, prevCode)
        assertTrue(prevSuccess)
        assertFalse(prevFailure)

        val nextCode = TotpManager.generateTotpCode(validSecret, fixedTimeSeconds + 30L)
        val nextVm = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (nextSuccess, nextFailure) = verifyDiagnostic(nextVm, nextCode)
        assertTrue(nextSuccess)
        assertFalse(nextFailure)
    }

    @Test
    fun `input shorter or longer than six digits is rejected`() {
        val (prefs, _) = createSecurityPreferences()
        prefs.totpSecret = validSecret
        val validCode = TotpManager.generateTotpCode(validSecret, fixedTimeSeconds)

        val vmShort = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (shortSuccess, shortFailure) = verifyDiagnostic(vmShort, validCode.take(5), useUiInput = false)
        assertFalse(shortSuccess)
        assertTrue(shortFailure)
        assertFalse(vmShort.uiState.value.isAuthenticated)

        val vmLong = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (longSuccess, longFailure) = verifyDiagnostic(vmLong, validCode + "9", useUiInput = false)
        assertFalse(longSuccess)
        assertTrue(longFailure)
        assertFalse(vmLong.uiState.value.isAuthenticated)
    }

    @Test
    fun `input containing non-digits is rejected`() {
        val (prefs, _) = createSecurityPreferences()
        prefs.totpSecret = validSecret
        val validCode = TotpManager.generateTotpCode(validSecret, fixedTimeSeconds)

        val vmAlpha = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (alphaSuccess, alphaFailure) = verifyDiagnostic(
            vmAlpha,
            "a" + validCode.drop(1),
            useUiInput = false
        )
        assertFalse(alphaSuccess)
        assertTrue(alphaFailure)
        assertFalse(vmAlpha.uiState.value.isAuthenticated)

        val vmSpaced = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (spacedSuccess, spacedFailure) = verifyDiagnostic(
            vmSpaced,
            validCode.substring(0, 3) + " " + validCode.substring(3),
            useUiInput = false
        )
        assertFalse(spacedSuccess)
        assertTrue(spacedFailure)
        assertFalse(vmSpaced.uiState.value.isAuthenticated)
    }

    @Test
    fun `onboarding sets isTotpVerified only after genuine verification and works with DiagnosticViewModel`() {
        val (prefs, _) = createSecurityPreferences()
        val onboardingVm = OnboardingViewModel(prefs) { fixedTimeSeconds }

        assertFalse(prefs.isTotpVerified)
        assertFalse(onboardingVm.uiState.value.isTotpVerified)

        val generatedSecret = onboardingVm.uiState.value.totpSecret
        val validCode = TotpManager.generateTotpCode(generatedSecret, fixedTimeSeconds)
        val guaranteedWrongCode = if (validCode == "000000") "999999" else "000000"

        // Invalid code must not verify TOTP
        onboardingVm.onTotpCodeChanged(guaranteedWrongCode)
        assertFalse(onboardingVm.verifyTotp())
        assertFalse(prefs.isTotpVerified)
        assertFalse(onboardingVm.uiState.value.isTotpVerified)
        assertNotNull(onboardingVm.uiState.value.totpError)

        // Valid code verifies TOTP and persists encrypted secret
        onboardingVm.onTotpCodeChanged(validCode)
        assertTrue(onboardingVm.verifyTotp())
        assertTrue(prefs.isTotpVerified)
        assertTrue(onboardingVm.uiState.value.isTotpVerified)

        // Persisted encrypted secret authenticates in DiagnosticViewModel
        val diagnosticVm = DiagnosticViewModel(prefs) { fixedTimeSeconds }
        val (authSuccess, authFailure) = verifyDiagnostic(diagnosticVm, validCode)
        assertTrue(authSuccess)
        assertFalse(authFailure)
        assertTrue(diagnosticVm.uiState.value.isAuthenticated)
    }
}
