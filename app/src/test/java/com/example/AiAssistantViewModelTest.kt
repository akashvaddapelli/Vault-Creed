package com.example

import com.example.data.ai.GeminiSecurityAssistantService
import com.example.data.ai.SecurityPostureReport
import com.example.data.ai.SecurityRecommendation
import com.example.data.ai.SystemPostureSnapshot
import com.example.data.storage.contract.StorageHealthService
import com.example.data.storage.model.StorageHealthMetrics
import com.example.data.storage.model.StorageHealthStatus
import com.example.ui.ai.AiAssistantViewModel
import com.example.ui.ai.ChatStreamState
import com.example.ui.ai.PostureSettingsSnapshot
import com.example.ui.ai.PostureUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AiAssistantViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createHealthService() = object : StorageHealthService {
        override suspend fun getStorageHealthMetrics(): Result<StorageHealthMetrics> =
            Result.success(
                StorageHealthMetrics(
                    totalEncryptedItems = 3,
                    totalEncryptedStorageSizeBytes = 1024L,
                    totalMetadataRecords = 3,
                    trashSizeBytes = 0L,
                    quarantineSizeBytes = 0L,
                    temporaryStorageUsageBytes = 0L,
                    cacheUsageBytes = 0L,
                    availableDeviceStorageBytes = 10_000_000L,
                    estimatedRemainingVaultCapacityBytes = 10_000_000L,
                    integrityFailuresCount = 0,
                    corruptedItemsCount = 0,
                    healthStatus = StorageHealthStatus.EXCELLENT
                )
            )

        override suspend fun performHealthCheck(): Result<StorageHealthMetrics> = getStorageHealthMetrics()
    }

    private fun defaultSettings() = PostureSettingsSnapshot(
        autoLockTimeoutSeconds = 60,
        sessionTimeoutSeconds = 300,
        clipboardClearTimeoutSeconds = 30,
        requirePinForSensitive = true
    )

    @Test
    fun `sendMessage streams and appends assistant response`() = runTest {
        val fakeAiService = object : GeminiSecurityAssistantService {
            override fun startNewChat() {}
            override fun sendChatMessageStream(message: String): Flow<String> = flow {
                emit("AES-256-GCM ")
                emit("protects your vault.")
            }
            override suspend fun analyzeSystemPosture(snapshot: SystemPostureSnapshot): SecurityPostureReport {
                error("Unused")
            }
        }

        val viewModel = AiAssistantViewModel(
            aiService = fakeAiService,
            storageHealthService = createHealthService(),
            postureSettingsProvider = ::defaultSettings,
            ioDispatcher = testDispatcher,
            errorLogger = { _, _ -> }
        )

        viewModel.sendMessage("How does encryption work?")
        advanceUntilIdle()

        val messages = viewModel.messages.value
        assertEquals(2, messages.size)
        assertTrue(messages[0].isUser)
        assertEquals("AES-256-GCM protects your vault.", messages[1].text)
        assertEquals(ChatStreamState.Idle, viewModel.chatState.value)
    }

    @Test
    fun `sendMessage surfaces real error when AI call fails`() = runTest {
        val fakeAiService = object : GeminiSecurityAssistantService {
            override fun startNewChat() {}
            override fun sendChatMessageStream(message: String): Flow<String> = flow {
                throw IllegalStateException("App Check attestation failed (403)")
            }
            override suspend fun analyzeSystemPosture(snapshot: SystemPostureSnapshot): SecurityPostureReport {
                error("Unused")
            }
        }

        val viewModel = AiAssistantViewModel(
            aiService = fakeAiService,
            storageHealthService = createHealthService(),
            postureSettingsProvider = ::defaultSettings,
            ioDispatcher = testDispatcher,
            errorLogger = { _, _ -> }
        )

        viewModel.sendMessage("Check status")
        advanceUntilIdle()

        val state = viewModel.chatState.value
        assertTrue(state is ChatStreamState.Error)
        assertEquals("App Check attestation failed (403)", (state as ChatStreamState.Error).message)
    }

    @Test
    fun `runSecurityPostureCheck emits structured report`() = runTest {
        val expectedReport = SecurityPostureReport(
            overallRating = "STRONG",
            summary = "Storage health and timeout settings look solid.",
            recommendations = listOf(
                SecurityRecommendation(
                    title = "Keep 60s auto-lock",
                    priority = "LOW",
                    action = "Maintain your current background lock timeout."
                )
            )
        )

        val fakeAiService = object : GeminiSecurityAssistantService {
            override fun startNewChat() {}
            override fun sendChatMessageStream(message: String): Flow<String> = flow {}
            override suspend fun analyzeSystemPosture(snapshot: SystemPostureSnapshot): SecurityPostureReport {
                assertEquals("EXCELLENT", snapshot.healthStatus)
                assertEquals(3, snapshot.totalEncryptedItems)
                assertEquals(60, snapshot.autoLockTimeoutSeconds)
                return expectedReport
            }
        }

        val viewModel = AiAssistantViewModel(
            aiService = fakeAiService,
            storageHealthService = createHealthService(),
            postureSettingsProvider = ::defaultSettings,
            ioDispatcher = testDispatcher,
            errorLogger = { _, _ -> }
        )

        viewModel.runSecurityPostureCheck()
        advanceUntilIdle()

        val state = viewModel.postureState.value
        assertTrue(state is PostureUiState.Success)
        assertEquals("STRONG", (state as PostureUiState.Success).report.overallRating)
    }
}
