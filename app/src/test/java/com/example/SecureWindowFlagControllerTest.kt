package com.example

import com.example.security.SecureFlagWindowAdapter
import com.example.security.SecureWindowFlagController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests verifying [SecureWindowFlagController] token reference counting and state restoration.
 * Note: This verifies controller logic only; real Android WindowManager / Dialog SecureFlagPolicy
 * screenshot and Recents blocking requires verification on an Android emulator or physical device.
 */
class SecureWindowFlagControllerTest {

    private class FakeWindowAdapter(
        var flagSecureEnabled: Boolean = false
    ) : SecureFlagWindowAdapter {
        var enableCalls = 0
        var disableCalls = 0

        override fun hasFlagSecure(): Boolean = flagSecureEnabled

        override fun setFlagSecure(enabled: Boolean) {
            if (enabled) enableCalls++ else disableCalls++
            flagSecureEnabled = enabled
        }
    }

    @Test
    fun `single token acquire sets flag secure and release restores cleared state`() {
        val adapter = FakeWindowAdapter(flagSecureEnabled = false)
        val controller = SecureWindowFlagController(adapter)

        controller.acquire("VaultHomeScreen")
        assertTrue(adapter.flagSecureEnabled)
        assertEquals(1, controller.activeTokenCount)

        controller.release("VaultHomeScreen")
        assertFalse(adapter.flagSecureEnabled)
        assertEquals(0, controller.activeTokenCount)
    }

    @Test
    fun `releasing nested viewer keeps flag secure enabled while parent vault screen remains active`() {
        val adapter = FakeWindowAdapter(flagSecureEnabled = false)
        val controller = SecureWindowFlagController(adapter)

        controller.acquire("MainActivityProtectedRoute")
        controller.acquire("CategoryDetailScreen")
        controller.acquire("SecureImageViewer")
        assertTrue(adapter.flagSecureEnabled)
        assertEquals(3, controller.activeTokenCount)

        // Closing SecureImageViewer must NOT clear FLAG_SECURE while CategoryDetailScreen is still shown
        controller.release("SecureImageViewer")
        assertTrue(adapter.flagSecureEnabled)
        assertEquals(0, adapter.disableCalls)
        assertEquals(2, controller.activeTokenCount)

        // Navigating back to Dashboard releases remaining protected route tokens and clears FLAG_SECURE
        controller.release("CategoryDetailScreen")
        assertTrue(adapter.flagSecureEnabled)
        controller.release("MainActivityProtectedRoute")
        assertFalse(adapter.flagSecureEnabled)
        assertEquals(1, adapter.disableCalls)
        assertEquals(0, controller.activeTokenCount)
    }

    @Test
    fun `preexisting flag secure state is preserved after all tokens are released`() {
        val adapter = FakeWindowAdapter(flagSecureEnabled = true)
        val controller = SecureWindowFlagController(adapter)

        controller.acquire("UniversalSearchScreen")
        assertTrue(adapter.flagSecureEnabled)

        controller.release("UniversalSearchScreen")
        assertTrue(adapter.flagSecureEnabled)
        assertEquals(0, adapter.disableCalls)
    }

    @Test
    fun `duplicate acquire and unknown release are safe no-ops`() {
        val adapter = FakeWindowAdapter(flagSecureEnabled = false)
        val controller = SecureWindowFlagController(adapter)

        controller.release("NonExistentToken")
        assertFalse(adapter.flagSecureEnabled)
        assertEquals(0, adapter.disableCalls)

        controller.acquire("CategoryDetailScreen")
        controller.acquire("CategoryDetailScreen")
        assertEquals(1, controller.activeTokenCount)
        assertTrue(adapter.flagSecureEnabled)

        controller.release("CategoryDetailScreen")
        controller.release("CategoryDetailScreen")
        assertFalse(adapter.flagSecureEnabled)
        assertEquals(0, controller.activeTokenCount)
    }
}
