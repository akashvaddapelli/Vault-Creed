package com.example.data.storage.impl

import com.example.data.storage.contract.SessionStorageService
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap

/**
 * Implementation of [SessionStorageService] managing ephemeral in-memory decrypted payloads.
 * Strictly complies with AGENTS.md Decryption & Security directives:
 * - Zero-disk trace: Decrypted content is held exclusively in memory buffers.
 * - Memory zeroing: Byte arrays are explicitly zero-filled before releasing memory allocations.
 */
class SessionStorageServiceImpl : SessionStorageService {

    // Key format: "$sessionId:$itemId"
    private val ephemeralStore = ConcurrentHashMap<String, ByteArray>()

    override suspend fun storeEphemeralPayload(
        sessionId: String,
        itemId: String,
        decryptedBytes: ByteArray
    ): Result<Unit> {
        return try {
            val key = "$sessionId:$itemId"
            // If previous entry existed, purge it safely
            ephemeralStore.remove(key)?.let { oldBytes ->
                Arrays.fill(oldBytes, 0.toByte())
            }
            ephemeralStore[key] = decryptedBytes
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun getEphemeralPayload(
        sessionId: String,
        itemId: String
    ): ByteArray? {
        val key = "$sessionId:$itemId"
        return ephemeralStore[key]
    }

    override suspend fun releaseSession(sessionId: String) {
        val keysToRemove = ephemeralStore.keys.filter { it.startsWith("$sessionId:") }
        keysToRemove.forEach { key ->
            ephemeralStore.remove(key)?.let { bytes ->
                Arrays.fill(bytes, 0.toByte())
            }
        }
    }

    override suspend fun purgeAllEphemeralData() {
        val keys = ArrayList(ephemeralStore.keys)
        keys.forEach { key ->
            ephemeralStore.remove(key)?.let { bytes ->
                Arrays.fill(bytes, 0.toByte())
            }
        }
        ephemeralStore.clear()
    }
}
