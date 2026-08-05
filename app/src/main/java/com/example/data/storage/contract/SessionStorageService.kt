package com.example.data.storage.contract

/**
 * Contract for managing ephemeral in-memory decrypted payloads.
 * Strictly enforces AGENTS.md ephemeral decryption rules:
 * - Never stores decrypted files on disk.
 * - Immediately releases in-memory byte buffers upon session timeout or explicit purge.
 */
interface SessionStorageService {
    suspend fun storeEphemeralPayload(sessionId: String, itemId: String, decryptedBytes: ByteArray): Result<Unit>
    suspend fun getEphemeralPayload(sessionId: String, itemId: String): ByteArray?
    suspend fun releaseSession(sessionId: String)
    suspend fun purgeAllEphemeralData()
}
