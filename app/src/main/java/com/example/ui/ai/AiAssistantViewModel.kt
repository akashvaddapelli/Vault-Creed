package com.example.ui.ai

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.SecurityPreferences
import com.example.data.ai.GeminiSecurityAssistantService
import com.example.data.ai.GeminiSecurityAssistantServiceImpl
import com.example.data.ai.SecurityPostureReport
import com.example.data.ai.SystemPostureSnapshot
import com.example.data.storage.contract.StorageHealthService
import com.example.data.storage.db.VaultDatabase
import com.example.data.storage.impl.StorageHealthServiceImpl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID

private const val TAG = "AiAssistantViewModel"
private const val AI_TIMEOUT_MS = 60_000L

data class AiChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val isUser: Boolean,
    val text: String,
    val timestamp: Long = System.currentTimeMillis()
)

sealed interface ChatStreamState {
    data object Idle : ChatStreamState
    data object Loading : ChatStreamState
    data class Streaming(val partialText: String) : ChatStreamState
    data class Error(val message: String) : ChatStreamState
}

sealed interface PostureUiState {
    data object Idle : PostureUiState
    data object Loading : PostureUiState
    data class Success(val report: SecurityPostureReport) : PostureUiState
    data class Error(val message: String) : PostureUiState
}

data class PostureSettingsSnapshot(
    val autoLockTimeoutSeconds: Int,
    val sessionTimeoutSeconds: Int,
    val clipboardClearTimeoutSeconds: Int,
    val requirePinForSensitive: Boolean
)

class AiAssistantViewModel(
    private val aiService: GeminiSecurityAssistantService,
    private val storageHealthService: StorageHealthService,
    private val postureSettingsProvider: () -> PostureSettingsSnapshot,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val errorLogger: (String, Throwable) -> Unit = { msg, tr -> Log.e(TAG, msg, tr) }
) : ViewModel() {

    private val _messages = MutableStateFlow<List<AiChatMessage>>(emptyList())
    val messages: StateFlow<List<AiChatMessage>> = _messages.asStateFlow()

    private val _chatState = MutableStateFlow<ChatStreamState>(ChatStreamState.Idle)
    val chatState: StateFlow<ChatStreamState> = _chatState.asStateFlow()

    private val _postureState = MutableStateFlow<PostureUiState>(PostureUiState.Idle)
    val postureState: StateFlow<PostureUiState> = _postureState.asStateFlow()

    private var lastFailedPrompt: String? = null

    fun sendMessage(rawPrompt: String) {
        val prompt = rawPrompt.trim()
        if (prompt.isEmpty()) return
        if (_chatState.value is ChatStreamState.Loading || _chatState.value is ChatStreamState.Streaming) {
            return
        }

        lastFailedPrompt = prompt
        _messages.value = _messages.value + AiChatMessage(isUser = true, text = prompt)
        _chatState.value = ChatStreamState.Loading

        viewModelScope.launch {
            val accumulated = StringBuilder()
            try {
                withTimeout(AI_TIMEOUT_MS) {
                    aiService.sendChatMessageStream(prompt).collect { chunk ->
                        if (chunk.isNotEmpty()) {
                            accumulated.append(chunk)
                            _chatState.value = ChatStreamState.Streaming(accumulated.toString())
                        }
                    }
                }

                val finalText = accumulated.toString().trim()
                if (finalText.isNotEmpty()) {
                    _messages.value = _messages.value + AiChatMessage(
                        isUser = false,
                        text = finalText
                    )
                    lastFailedPrompt = null
                    _chatState.value = ChatStreamState.Idle
                } else {
                    _chatState.value = ChatStreamState.Error("Gemini returned an empty response.")
                }
            } catch (e: TimeoutCancellationException) {
                errorLogger("Gemini chat request timed out", e)
                _chatState.value = ChatStreamState.Error(
                    "Request timed out after 60 seconds. Check connectivity and try again."
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorLogger("Gemini chat generation failed", e)
                _chatState.value = ChatStreamState.Error(
                    e.localizedMessage ?: "Failed to generate response from Gemini."
                )
            }
        }
    }

    fun retryLastMessage() {
        val prompt = lastFailedPrompt ?: return
        if (_chatState.value is ChatStreamState.Loading || _chatState.value is ChatStreamState.Streaming) {
            return
        }
        // Remove the trailing failed user message before re-sending cleanly
        val current = _messages.value
        if (current.lastOrNull()?.isUser == true && current.last().text == prompt) {
            _messages.value = current.dropLast(1)
        }
        sendMessage(prompt)
    }

    fun clearConversation() {
        aiService.startNewChat()
        _messages.value = emptyList()
        _chatState.value = ChatStreamState.Idle
        lastFailedPrompt = null
    }

    fun runSecurityPostureCheck() {
        if (_postureState.value is PostureUiState.Loading) return

        viewModelScope.launch {
            _postureState.value = PostureUiState.Loading
            try {
                val snapshot = withContext(ioDispatcher) {
                    val healthResult = storageHealthService.getStorageHealthMetrics()
                    val metrics = healthResult.getOrNull()
                    val settings = postureSettingsProvider()
                    SystemPostureSnapshot(
                        healthStatus = metrics?.healthStatus?.name ?: "UNKNOWN",
                        totalEncryptedItems = metrics?.totalEncryptedItems ?: 0,
                        totalStorageUsedBytes = metrics?.totalEncryptedStorageSizeBytes ?: 0L,
                        availableDeviceBytes = metrics?.availableDeviceStorageBytes ?: 0L,
                        integrityFailuresCount = metrics?.integrityFailuresCount ?: 0,
                        corruptedItemsCount = metrics?.corruptedItemsCount ?: 0,
                        autoLockTimeoutSeconds = settings.autoLockTimeoutSeconds,
                        sessionTimeoutSeconds = settings.sessionTimeoutSeconds,
                        clipboardClearSeconds = settings.clipboardClearTimeoutSeconds,
                        requirePinForSensitive = settings.requirePinForSensitive
                    )
                }

                val report = withTimeout(AI_TIMEOUT_MS) {
                    aiService.analyzeSystemPosture(snapshot)
                }
                _postureState.value = PostureUiState.Success(report)
            } catch (e: TimeoutCancellationException) {
                errorLogger("Security posture analysis timed out", e)
                _postureState.value = PostureUiState.Error(
                    "Security posture check timed out after 60 seconds. Please try again."
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorLogger("Security posture analysis failed", e)
                _postureState.value = PostureUiState.Error(
                    e.localizedMessage ?: "Failed to analyze system posture."
                )
            }
        }
    }

    fun dismissPostureReport() {
        _postureState.value = PostureUiState.Idle
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            val appContext = context.applicationContext
            val db = VaultDatabase.getInstance(appContext)
            val healthService = StorageHealthServiceImpl(appContext, db.vaultDao())
            val securityPreferences = SecurityPreferences(appContext)
            val aiService = GeminiSecurityAssistantServiceImpl()
            return AiAssistantViewModel(
                aiService = aiService,
                storageHealthService = healthService,
                postureSettingsProvider = {
                    PostureSettingsSnapshot(
                        autoLockTimeoutSeconds = securityPreferences.autoLockTimeoutSeconds,
                        sessionTimeoutSeconds = securityPreferences.sessionTimeoutSeconds,
                        clipboardClearTimeoutSeconds = securityPreferences.clipboardClearTimeoutSeconds,
                        requirePinForSensitive = securityPreferences.requirePinForSensitive
                    )
                }
            ) as T
        }
    }
}
