package com.example.data.ai

import com.google.firebase.Firebase
import com.google.firebase.ai.Chat
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONObject

data class SystemPostureSnapshot(
    val healthStatus: String,
    val totalEncryptedItems: Int,
    val totalStorageUsedBytes: Long,
    val availableDeviceBytes: Long,
    val integrityFailuresCount: Int,
    val corruptedItemsCount: Int,
    val autoLockTimeoutSeconds: Int,
    val sessionTimeoutSeconds: Int,
    val clipboardClearSeconds: Int,
    val requirePinForSensitive: Boolean
)

data class SecurityRecommendation(
    val title: String,
    val priority: String,
    val action: String
)

data class SecurityPostureReport(
    val overallRating: String,
    val summary: String,
    val recommendations: List<SecurityRecommendation>
)

interface GeminiSecurityAssistantService {
    fun startNewChat()
    fun sendChatMessageStream(message: String): Flow<String>
    suspend fun analyzeSystemPosture(snapshot: SystemPostureSnapshot): SecurityPostureReport
}

class GeminiSecurityAssistantServiceImpl : GeminiSecurityAssistantService {

    companion object {
        private const val MODEL_NAME = "gemini-3.8-flash"
    }

    private val chatModel by lazy {
        Firebase.ai.generativeModel(
            modelName = MODEL_NAME,
            systemInstruction = content {
                text(
                    "You are the Security & Diagnostics Assistant inside Android Helper, " +
                        "a privacy-first encrypted vault and system utility app. " +
                        "Provide clear, concise, accurate guidance on Android security, " +
                        "encryption hygiene (AES-256-GCM, PBKDF2, Android Keystore), TOTP 2FA, " +
                        "password best practices, and storage health. Never ask the user to " +
                        "paste private Vault PINs, TOTP secrets, recovery codes, or raw passwords."
                )
            }
        )
    }

    private val postureSchema by lazy {
        Schema.obj(
            properties = mapOf(
                "overallRating" to Schema.enumeration(
                    values = listOf("STRONG", "MODERATE", "NEEDS_ATTENTION"),
                    description = "Overall security and storage posture rating"
                ),
                "summary" to Schema.string(
                    description = "Concise 1-2 sentence assessment of the system metrics and timeout posture"
                ),
                "recommendations" to Schema.array(
                    items = Schema.obj(
                        properties = mapOf(
                            "title" to Schema.string(description = "Short actionable recommendation title"),
                            "priority" to Schema.enumeration(
                                values = listOf("HIGH", "MEDIUM", "LOW"),
                                description = "Priority level of the recommendation"
                            ),
                            "action" to Schema.string(description = "Specific 1-2 sentence step the user can take in Settings or Storage Health")
                        )
                    ),
                    description = "2 to 4 prioritized recommendations"
                )
            )
        )
    }

    private val postureModel by lazy {
        Firebase.ai.generativeModel(
            modelName = MODEL_NAME,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = postureSchema
            }
        )
    }

    private var activeChat: Chat? = null

    override fun startNewChat() {
        activeChat = chatModel.startChat()
    }

    override fun sendChatMessageStream(message: String): Flow<String> {
        val chat = activeChat ?: chatModel.startChat().also { activeChat = it }
        return chat.sendMessageStream(message).map { response ->
            response.text.orEmpty()
        }
    }

    override suspend fun analyzeSystemPosture(snapshot: SystemPostureSnapshot): SecurityPostureReport {
        val prompt = buildString {
            appendLine("Analyze these anonymized Level 1 Android Helper system metrics and security configuration settings:")
            appendLine("- Storage health status: ${snapshot.healthStatus}")
            appendLine("- Total encrypted items: ${snapshot.totalEncryptedItems}")
            appendLine("- Encrypted storage used bytes: ${snapshot.totalStorageUsedBytes}")
            appendLine("- Available device storage bytes: ${snapshot.availableDeviceBytes}")
            appendLine("- Integrity failures count: ${snapshot.integrityFailuresCount}")
            appendLine("- Corrupted items count: ${snapshot.corruptedItemsCount}")
            appendLine("- Auto-lock background timeout: ${snapshot.autoLockTimeoutSeconds} seconds")
            appendLine("- Decrypted session timeout: ${snapshot.sessionTimeoutSeconds} seconds")
            appendLine("- Clipboard auto-clear timeout: ${snapshot.clipboardClearSeconds} seconds")
            appendLine("- Require PIN for sensitive actions: ${snapshot.requirePinForSensitive}")
            appendLine("Provide an overall posture rating, a concise summary, and 2-4 practical recommendations.")
        }

        val response = postureModel.generateContent(prompt)
        val jsonText = response.text
            ?: throw IllegalStateException("Gemini returned an empty posture report.")

        val json = JSONObject(jsonText)
        val overallRating = json.getString("overallRating")
        val summary = json.getString("summary")
        val recsArray = json.getJSONArray("recommendations")
        val recommendations = (0 until recsArray.length()).map { index ->
            val obj = recsArray.getJSONObject(index)
            SecurityRecommendation(
                title = obj.getString("title"),
                priority = obj.getString("priority"),
                action = obj.getString("action")
            )
        }

        return SecurityPostureReport(
            overallRating = overallRating,
            summary = summary,
            recommendations = recommendations
        )
    }
}
