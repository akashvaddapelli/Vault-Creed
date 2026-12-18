package com.example.data.webvault

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class WebVaultStatusResponse(
    val trash: Boolean = false,
    val google: Boolean = true
)

sealed class WebVaultIndexFetchResult {
    data class Success(val bytes: ByteArray, val version: String?) : WebVaultIndexFetchResult()
    data object NotFound : WebVaultIndexFetchResult()
}

sealed class PutIndexResult {
    data class Success(val newVersion: String?) : PutIndexResult()
    data object Conflict409 : PutIndexResult()
}

data class UploadUrlResponse(
    val url: String,
    val id: String? = null
)

sealed class RemoteTrashActionResult {
    data object Success : RemoteTrashActionResult()
    data object NotFound404 : RemoteTrashActionResult()
    data object Gone404 : RemoteTrashActionResult()
}

class WebVaultApiException(
    val httpStatus: Int,
    val errorCode: String?,
    val endpoint: String
) : IOException(
    if (!errorCode.isNullOrBlank()) "$endpoint failed ($httpStatus): $errorCode"
    else "$endpoint failed: HTTP $httpStatus"
) {
    val isPermanentClientError: Boolean
        get() = httpStatus == 400 && (errorCode == "protected" || errorCode == "bad_id")
}

interface WebVaultApi {
    suspend fun getStatus(idToken: String): Result<WebVaultStatusResponse>
    suspend fun getMeta(idToken: String): Result<String>
    suspend fun getIndex(idToken: String): Result<WebVaultIndexFetchResult>
    suspend fun putIndex(idToken: String, encryptedBytes: ByteArray, expectedVersion: String?): Result<PutIndexResult>
    suspend fun requestUploadUrl(idToken: String, sizeBytes: Long): Result<UploadUrlResponse>
    suspend fun uploadEncryptedFile(idToken: String, uploadUrl: String, file: File): Result<String>
    suspend fun deleteFile(idToken: String, driveFileId: String): Result<RemoteTrashActionResult>
    suspend fun restoreFile(idToken: String, driveFileId: String): Result<RemoteTrashActionResult>
    suspend fun purgeFile(idToken: String, driveFileId: String): Result<RemoteTrashActionResult>
}

class HttpWebVaultApi(
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val client: OkHttpClient = defaultClient()
) : WebVaultApi {

    companion object {
        const val DEFAULT_BASE_URL = "https://android-helper-api.akashvaddapelli10.workers.dev"
        private const val HEADER_INDEX_VERSION = "X-Index-Version"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()
        const val STREAM_BUFFER_SIZE = 1024 * 1024 // 1 MiB streaming chunks

        fun defaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .build()
        }
    }

    private val normalizedBaseUrl = baseUrl.trimEnd('/')

    override suspend fun getStatus(idToken: String): Result<WebVaultStatusResponse> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$normalizedBaseUrl/api/status")
                .header("Authorization", "Bearer $idToken")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        WebVaultApiException(response.code, parseApiErrorCode(body), "GET /api/status")
                    )
                }
                val json = try {
                    JSONObject(body)
                } catch (_: Exception) {
                    JSONObject()
                }
                val googleConnected = if (json.has("google")) json.optBoolean("google", true) else true
                Result.success(
                    WebVaultStatusResponse(
                        trash = json.optBoolean("trash", false),
                        google = googleConnected
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(WebVaultSecretSanitizer.sanitizeThrowable(e, listOf(idToken), "Status request failed"))
        }
    }

    override suspend fun getMeta(idToken: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$normalizedBaseUrl/api/meta")
                .header("Authorization", "Bearer $idToken")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        WebVaultApiException(response.code, parseApiErrorCode(body), "GET /api/meta")
                    )
                }
                if (body.isBlank()) {
                    return@withContext Result.failure(IOException("GET /api/meta returned empty body"))
                }
                Result.success(body)
            }
        } catch (e: Exception) {
            Result.failure(WebVaultSecretSanitizer.sanitizeThrowable(e, listOf(idToken), "Meta request failed"))
        }
    }

    override suspend fun getIndex(idToken: String): Result<WebVaultIndexFetchResult> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$normalizedBaseUrl/api/index")
                .header("Authorization", "Bearer $idToken")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@withContext Result.success(WebVaultIndexFetchResult.NotFound)
                }
                if (!response.isSuccessful) {
                    val rawBody = response.body?.string().orEmpty()
                    return@withContext Result.failure(
                        WebVaultApiException(response.code, parseApiErrorCode(rawBody), "GET /api/index")
                    )
                }
                val bytes = response.body?.bytes() ?: ByteArray(0)
                val version = response.header(HEADER_INDEX_VERSION)
                    ?: response.header("ETag")
                Result.success(WebVaultIndexFetchResult.Success(bytes = bytes, version = version))
            }
        } catch (e: Exception) {
            Result.failure(WebVaultSecretSanitizer.sanitizeThrowable(e, listOf(idToken), "Index fetch failed"))
        }
    }

    override suspend fun putIndex(
        idToken: String,
        encryptedBytes: ByteArray,
        expectedVersion: String?
    ): Result<PutIndexResult> = withContext(Dispatchers.IO) {
        try {
            val builder = Request.Builder()
                .url("$normalizedBaseUrl/api/index")
                .header("Authorization", "Bearer $idToken")
                .put(encryptedBytes.toRequestBody(OCTET_STREAM_MEDIA_TYPE))
            if (!expectedVersion.isNullOrBlank()) {
                builder.header(HEADER_INDEX_VERSION, expectedVersion)
            }
            client.newCall(builder.build()).execute().use { response ->
                if (response.code == 409) {
                    val rawBody = response.body?.string().orEmpty()
                    val code = parseApiErrorCode(rawBody)
                    return@withContext if (code == "index_changed") {
                        Result.success(PutIndexResult.Conflict409)
                    } else {
                        Result.failure(WebVaultApiException(409, code ?: "conflict", "PUT /api/index"))
                    }
                }
                if (!response.isSuccessful) {
                    val rawBody = response.body?.string().orEmpty()
                    return@withContext Result.failure(
                        WebVaultApiException(response.code, parseApiErrorCode(rawBody), "PUT /api/index")
                    )
                }
                val nextVersion = response.header(HEADER_INDEX_VERSION)
                    ?: response.header("ETag")
                Result.success(PutIndexResult.Success(newVersion = nextVersion))
            }
        } catch (e: Exception) {
            Result.failure(WebVaultSecretSanitizer.sanitizeThrowable(e, listOf(idToken), "Index update failed"))
        }
    }

    override suspend fun requestUploadUrl(
        idToken: String,
        sizeBytes: Long
    ): Result<UploadUrlResponse> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("size", sizeBytes)
            }.toString()
            val request = Request.Builder()
                .url("$normalizedBaseUrl/api/upload")
                .header("Authorization", "Bearer $idToken")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            client.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        WebVaultApiException(response.code, parseApiErrorCode(rawBody), "POST /api/upload")
                    )
                }
                val json = JSONObject(rawBody)
                val url = json.optString("url", "")
                val id = json.optString("id", "").takeIf { it.isNotBlank() }
                if (url.isBlank()) {
                    return@withContext Result.failure(IOException("POST /api/upload missing upload url"))
                }
                Result.success(UploadUrlResponse(url = url, id = id))
            }
        } catch (e: Exception) {
            Result.failure(WebVaultSecretSanitizer.sanitizeThrowable(e, listOf(idToken), "Upload initialization failed"))
        }
    }

    override suspend fun uploadEncryptedFile(
        idToken: String,
        uploadUrl: String,
        file: File
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val resolvedUrl = if (uploadUrl.startsWith("/")) "$normalizedBaseUrl$uploadUrl" else uploadUrl
            val streamingBody = object : RequestBody() {
                override fun contentType(): MediaType = OCTET_STREAM_MEDIA_TYPE
                override fun contentLength(): Long = file.length()
                override fun writeTo(sink: BufferedSink) {
                    val buf = ByteArray(STREAM_BUFFER_SIZE)
                    try {
                        FileInputStream(file).use { input ->
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                sink.write(buf, 0, read)
                            }
                        }
                    } finally {
                        buf.fill(0)
                    }
                }
            }

            val builder = Request.Builder()
                .url(resolvedUrl)
                .put(streamingBody)
            if (resolvedUrl.startsWith(normalizedBaseUrl)) {
                builder.header("Authorization", "Bearer $idToken")
            }

            client.newCall(builder.build()).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        WebVaultApiException(response.code, parseApiErrorCode(rawBody), "PUT /api/upload")
                    )
                }
                val parsedId = try {
                    if (rawBody.isNotBlank()) {
                        JSONObject(rawBody).optString("id", "").takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                } catch (_: Exception) {
                    null
                }
                if (parsedId.isNullOrBlank()) {
                    return@withContext Result.failure(IOException("Upload response missing Drive file id"))
                }
                Result.success(parsedId)
            }
        } catch (e: Exception) {
            Result.failure(WebVaultSecretSanitizer.sanitizeThrowable(e, listOf(idToken), "Encrypted upload failed"))
        }
    }

    override suspend fun deleteFile(
        idToken: String,
        driveFileId: String
    ): Result<RemoteTrashActionResult> = postTrashAction(idToken, "/api/delete", driveFileId)

    override suspend fun restoreFile(
        idToken: String,
        driveFileId: String
    ): Result<RemoteTrashActionResult> = postTrashAction(idToken, "/api/restore", driveFileId)

    override suspend fun purgeFile(
        idToken: String,
        driveFileId: String
    ): Result<RemoteTrashActionResult> = postTrashAction(idToken, "/api/purge", driveFileId)

    private suspend fun postTrashAction(
        idToken: String,
        path: String,
        driveFileId: String
    ): Result<RemoteTrashActionResult> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("id", driveFileId)
            }.toString()
            val request = Request.Builder()
                .url("$normalizedBaseUrl$path")
                .header("Authorization", "Bearer $idToken")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            client.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (response.code == 404) {
                    val code = parseApiErrorCode(rawBody)
                    return@withContext when (path) {
                        "/api/delete" -> Result.success(RemoteTrashActionResult.Success)
                        "/api/restore" -> if (code == "gone") {
                            Result.success(RemoteTrashActionResult.Gone404)
                        } else {
                            Result.success(RemoteTrashActionResult.NotFound404)
                        }
                        else -> Result.success(RemoteTrashActionResult.NotFound404)
                    }
                }
                if (!response.isSuccessful) {
                    val code = parseApiErrorCode(rawBody)
                    return@withContext Result.failure(
                        WebVaultApiException(response.code, code, "POST $path")
                    )
                }
                Result.success(RemoteTrashActionResult.Success)
            }
        } catch (e: Exception) {
            Result.failure(WebVaultSecretSanitizer.sanitizeThrowable(e, listOf(idToken), "Remote trash action failed"))
        }
    }

    private fun parseApiErrorCode(rawBody: String?): String? {
        if (rawBody.isNullOrBlank()) return null
        return try {
            JSONObject(rawBody).optString("error", "").trim().takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }
}
