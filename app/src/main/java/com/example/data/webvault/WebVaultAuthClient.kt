package com.example.data.webvault

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class FirebaseSignInResult(
    val idToken: String,
    val refreshToken: String,
    val expiresInSeconds: Long
)

data class FirebaseRefreshResult(
    val idToken: String,
    val refreshToken: String,
    val expiresInSeconds: Long
)

interface WebVaultAuthClient {
    suspend fun signInWithPassword(
        apiKey: String,
        email: String,
        passwordChars: CharArray
    ): Result<FirebaseSignInResult>

    suspend fun refreshIdToken(
        apiKey: String,
        refreshToken: String
    ): Result<FirebaseRefreshResult>
}

class HttpWebVaultAuthClient(
    private val client: OkHttpClient = defaultClient()
) : WebVaultAuthClient {

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val SIGN_IN_ENDPOINT = "https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword"
        private const val TOKEN_REFRESH_ENDPOINT = "https://securetoken.googleapis.com/v1/token"

        fun defaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }
    }

    override suspend fun signInWithPassword(
        apiKey: String,
        email: String,
        passwordChars: CharArray
    ): Result<FirebaseSignInResult> = withContext(Dispatchers.IO) {
        var passwordStr: String? = null
        var bodyBytes: ByteArray? = null
        try {
            if (apiKey.isBlank()) {
                return@withContext Result.failure(IllegalStateException("WEB_FIREBASE_API_KEY is missing"))
            }
            passwordStr = String(passwordChars)
            val json = JSONObject().apply {
                put("email", email.trim())
                put("password", passwordStr)
                put("returnSecureToken", true)
            }.toString()
            bodyBytes = json.toByteArray(Charsets.UTF_8)
            val encodedKey = URLEncoder.encode(apiKey.trim(), "UTF-8")
            val request = Request.Builder()
                .url("$SIGN_IN_ENDPOINT?key=$encodedKey")
                .post(bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val rawMessage = extractFirebaseErrorMessage(rawBody) ?: "Sign-in failed (HTTP ${response.code})"
                    val safeMessage = WebVaultSecretSanitizer.sanitizeMessage(
                        rawMessage,
                        listOfNotNull(apiKey, passwordStr)
                    )
                    return@withContext Result.failure(IOException(safeMessage))
                }
                val parsed = JSONObject(rawBody)
                val idToken = parsed.optString("idToken", "")
                val refreshToken = parsed.optString("refreshToken", "")
                val expiresIn = parsed.optString("expiresIn", "3600").toLongOrNull() ?: 3600L
                if (idToken.isBlank() || refreshToken.isBlank()) {
                    return@withContext Result.failure(IOException("Incomplete Firebase Auth sign-in response"))
                }
                Result.success(
                    FirebaseSignInResult(
                        idToken = idToken,
                        refreshToken = refreshToken,
                        expiresInSeconds = expiresIn
                    )
                )
            }
        } catch (e: Exception) {
            val encodedKey = runCatching { URLEncoder.encode(apiKey.trim(), "UTF-8") }.getOrNull()
            Result.failure(
                WebVaultSecretSanitizer.sanitizeThrowable(
                    e,
                    listOfNotNull(apiKey.trim(), encodedKey, passwordStr),
                    "Authentication request failed"
                )
            )
        } finally {
            passwordChars.fill('\u0000')
            bodyBytes?.fill(0)
            @Suppress("UNUSED_VALUE")
            passwordStr = null
        }
    }

    override suspend fun refreshIdToken(
        apiKey: String,
        refreshToken: String
    ): Result<FirebaseRefreshResult> = withContext(Dispatchers.IO) {
        try {
            if (apiKey.isBlank()) {
                return@withContext Result.failure(IllegalStateException("WEB_FIREBASE_API_KEY is missing"))
            }
            if (refreshToken.isBlank()) {
                return@withContext Result.failure(IllegalStateException("Refresh token is missing"))
            }
            val encodedKey = URLEncoder.encode(apiKey.trim(), "UTF-8")
            val formBody = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", refreshToken)
                .build()
            val request = Request.Builder()
                .url("$TOKEN_REFRESH_ENDPOINT?key=$encodedKey")
                .post(formBody)
                .build()

            client.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val rawMessage = extractFirebaseErrorMessage(rawBody) ?: "Token refresh failed (HTTP ${response.code})"
                    val safeMessage = WebVaultSecretSanitizer.sanitizeMessage(
                        rawMessage,
                        listOf(apiKey.trim(), refreshToken)
                    )
                    return@withContext Result.failure(IOException(safeMessage))
                }
                val parsed = JSONObject(rawBody)
                val idToken = parsed.optString("id_token", "")
                val nextRefresh = parsed.optString("refresh_token", refreshToken)
                val expiresIn = parsed.optString("expires_in", "3600").toLongOrNull() ?: 3600L
                if (idToken.isBlank()) {
                    return@withContext Result.failure(IOException("Missing id_token in Firebase refresh response"))
                }
                Result.success(
                    FirebaseRefreshResult(
                        idToken = idToken,
                        refreshToken = nextRefresh,
                        expiresInSeconds = expiresIn
                    )
                )
            }
        } catch (e: Exception) {
            val encodedKey = runCatching { URLEncoder.encode(apiKey.trim(), "UTF-8") }.getOrNull()
            Result.failure(
                WebVaultSecretSanitizer.sanitizeThrowable(
                    e,
                    listOfNotNull(apiKey.trim(), encodedKey, refreshToken),
                    "Token refresh request failed"
                )
            )
        }
    }

    private fun extractFirebaseErrorMessage(rawBody: String): String? {
        return try {
            val root = JSONObject(rawBody)
            val errObj = root.optJSONObject("error")
            errObj?.optString("message")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }
}
