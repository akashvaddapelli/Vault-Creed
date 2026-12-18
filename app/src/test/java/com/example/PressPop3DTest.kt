package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.ui.theme.AndroidHelperTheme
import com.example.ui.theme.LocalPressPop3DReduceMotionOverride
import com.example.ui.theme.LocalPressPop3DSnapshotObserver
import com.example.ui.theme.PressPop3DVisualSnapshot
import com.example.ui.theme.pressPop3DClickable
import com.example.ui.vault.password.PasswordCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w411dp-h900dp")
class PressPop3DTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun restStateIsFlat2D() {
        var latest: PressPop3DVisualSnapshot? = null

        composeTestRule.setContent {
            AndroidHelperTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalPressPop3DReduceMotionOverride provides false,
                    LocalPressPop3DSnapshotObserver provides { latest = it }
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 200.dp, height = 100.dp)
                            .pressPop3DClickable(shape = RoundedCornerShape(20.dp)) {}
                            .testTag("pop_card")
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        val rest = latest
        assertNotNull("Expected graphicsLayer snapshot at rest", rest)
        assertEquals(0f, rest!!.progress, 0.001f)
        assertEquals(1f, rest.scaleX, 0.001f)
        assertEquals(1f, rest.scaleY, 0.001f)
        assertEquals(0f, rest.translationY, 0.001f)
        assertEquals(0f, rest.shadowElevation, 0.001f)
        assertEquals(0f, rest.rotationX, 0.001f)
        assertEquals(0f, rest.rotationY, 0.001f)
    }

    @Test
    fun pressPopsInto3DWithDirectionalTiltAndSpringsBackWithoutBounce() {
        composeTestRule.mainClock.autoAdvance = false
        var latest: PressPop3DVisualSnapshot? = null
        var clickCount = 0

        composeTestRule.setContent {
            AndroidHelperTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalPressPop3DReduceMotionOverride provides false,
                    LocalPressPop3DSnapshotObserver provides { latest = it }
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 200.dp, height = 100.dp)
                            .pressPop3DClickable(shape = RoundedCornerShape(20.dp)) {
                                clickCount++
                            }
                            .testTag("pop_card")
                    )
                }
            }
        }

        composeTestRule.waitForIdle()

        // Press near top-right corner so normX > 0 (rotationY > 0) and normY < 0 (rotationX > 0)
        composeTestRule.onNodeWithTag("pop_card").performTouchInput {
            down(Offset(x = width * 0.9f, y = height * 0.1f))
        }
        composeTestRule.mainClock.advanceTimeBy(150L)
        composeTestRule.waitForIdle()

        val pressedTopRight = latest!!
        assertTrue("Expected press progress near 1f, was ${pressedTopRight.progress}", pressedTopRight.progress > 0.95f)
        assertTrue("Expected scaleX ~ 1.03, was ${pressedTopRight.scaleX}", pressedTopRight.scaleX > 1.025f)
        assertTrue("Expected scaleY ~ 1.03, was ${pressedTopRight.scaleY}", pressedTopRight.scaleY > 1.025f)
        assertTrue("Expected negative Y lift, was ${pressedTopRight.translationY}", pressedTopRight.translationY < -1f)
        assertTrue("Expected positive 3D shadowElevation, was ${pressedTopRight.shadowElevation}", pressedTopRight.shadowElevation > 4f)
        assertTrue("Expected positive rotationX for top press, was ${pressedTopRight.rotationX}", pressedTopRight.rotationX > 1.5f)
        assertTrue("Expected positive rotationY for right press, was ${pressedTopRight.rotationY}", pressedTopRight.rotationY > 1.5f)
        assertTrue("Expected tilt <= 4 degrees, got (${pressedTopRight.rotationX}, ${pressedTopRight.rotationY})",
            pressedTopRight.rotationX <= 4.01f && pressedTopRight.rotationY <= 4.01f
        )

        // Release and verify smooth non-bouncing spring back to flat 2D
        composeTestRule.onNodeWithTag("pop_card").performTouchInput {
            up()
        }
        assertEquals(1, clickCount)

        repeat(10) {
            composeTestRule.mainClock.advanceTimeBy(20L)
            composeTestRule.waitForIdle()
            val frame = latest!!
            assertTrue("Release should not overshoot below scale 1.0 (was ${frame.scaleX})", frame.scaleX >= 1.0f - 0.001f)
            assertTrue("Release should not overshoot positive translationY (was ${frame.translationY})", frame.translationY <= 0.001f)
            assertTrue("Release should not go negative on shadowElevation (was ${frame.shadowElevation})", frame.shadowElevation >= 0f)
        }

        composeTestRule.mainClock.advanceTimeBy(150L)
        composeTestRule.waitForIdle()

        val released = latest!!
        assertEquals(0f, released.progress, 0.005f)
        assertEquals(1f, released.scaleX, 0.005f)
        assertEquals(1f, released.scaleY, 0.005f)
        assertEquals(0f, released.translationY, 0.05f)
        assertEquals(0f, released.shadowElevation, 0.05f)
        assertEquals(0f, released.rotationX, 0.05f)
        assertEquals(0f, released.rotationY, 0.05f)

        // Press near bottom-left corner and verify opposite directional tilt
        composeTestRule.onNodeWithTag("pop_card").performTouchInput {
            down(Offset(x = width * 0.1f, y = height * 0.9f))
        }
        composeTestRule.mainClock.advanceTimeBy(150L)
        composeTestRule.waitForIdle()

        val pressedBottomLeft = latest!!
        assertTrue("Expected negative rotationX for bottom press, was ${pressedBottomLeft.rotationX}", pressedBottomLeft.rotationX < -1.5f)
        assertTrue("Expected negative rotationY for left press, was ${pressedBottomLeft.rotationY}", pressedBottomLeft.rotationY < -1.5f)
    }

    @Test
    fun reduceMotionSkipsLiftShadowAndTiltWithSubtleScaleOnly() {
        composeTestRule.mainClock.autoAdvance = false
        var latest: PressPop3DVisualSnapshot? = null

        composeTestRule.setContent {
            AndroidHelperTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalPressPop3DReduceMotionOverride provides true,
                    LocalPressPop3DSnapshotObserver provides { latest = it }
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 200.dp, height = 100.dp)
                            .pressPop3DClickable(shape = RoundedCornerShape(20.dp)) {}
                            .testTag("pop_card")
                    )
                }
            }
        }

        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("pop_card").performTouchInput {
            down(Offset(x = width * 0.9f, y = height * 0.1f))
        }
        composeTestRule.mainClock.advanceTimeBy(150L)
        composeTestRule.waitForIdle()

        val pressed = latest!!
        assertTrue("Expected subtle ~1.01 scale under reduce motion, was ${pressed.scaleX}", pressed.scaleX in 1.008f..1.012f)
        assertEquals(0f, pressed.translationY, 0.001f)
        assertEquals(0f, pressed.shadowElevation, 0.001f)
        assertEquals(0f, pressed.rotationX, 0.001f)
        assertEquals(0f, pressed.rotationY, 0.001f)
    }

    @Test
    fun vaultCardStartsFlat2DAtRest() {
        val snapshots = mutableListOf<PressPop3DVisualSnapshot>()
        val item = VaultItemPayload.Password(
            metadata = BaseVaultItem(
                id = "pw-test-1",
                title = "Example Service",
                category = VaultCategoryType.PASSWORDS
            ),
            username = "user",
            email = "user@example.com",
            passwordStrength = "Strong",
            categoryName = "Personal"
        )

        composeTestRule.setContent {
            AndroidHelperTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalPressPop3DReduceMotionOverride provides false,
                    LocalPressPop3DSnapshotObserver provides { snapshots.add(it) }
                ) {
                    PasswordCard(
                        item = item,
                        onClick = {},
                        onFavoriteClick = {}
                    )
                }
            }
        }

        composeTestRule.waitForIdle()
        assertTrue("Expected PasswordCard interactive nodes to report rest snapshots", snapshots.isNotEmpty())
        snapshots.forEach { snapshot ->
            assertEquals(0f, snapshot.shadowElevation, 0.001f)
            assertEquals(0f, snapshot.translationY, 0.001f)
            assertEquals(1f, snapshot.scaleX, 0.001f)
            assertEquals(0f, snapshot.rotationX, 0.001f)
            assertEquals(0f, snapshot.rotationY, 0.001f)
        }
    }
}
