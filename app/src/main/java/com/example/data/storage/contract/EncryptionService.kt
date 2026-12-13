package com.example.data.storage.contract

/**
 * Interface contract for hardware-backed encryption and key management.
 * Provides abstraction over AES-256-GCM hardware key operations and key rotation.
 */
interface EncryptionService {
    suspend fun encrypt(plaintext: ByteArray): Result<ByteArray>
    suspend fun decrypt(ciphertext: ByteArray): Result<ByteArray>
    suspend fun encryptWithAad(plaintext: ByteArray, associatedData: ByteArray): Result<ByteArray> =
        encrypt(plaintext)
    suspend fun decryptWithAad(ciphertext: ByteArray, associatedData: ByteArray): Result<ByteArray> =
        decrypt(ciphertext)
    suspend fun rotateKeys(): Result<Unit>
    suspend fun validateKeyIntegrity(): Result<Boolean>
    fun getSecurityProfileVersion(): Int
    suspend fun migrateKeyProfile(targetVersion: Int): Result<Unit>
}
