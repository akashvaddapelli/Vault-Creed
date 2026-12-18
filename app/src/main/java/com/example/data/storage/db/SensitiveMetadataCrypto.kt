package com.example.data.storage.db

import android.content.Context
import android.util.Base64
import com.example.data.model.BaseVaultItem
import com.example.data.model.VaultCategoryType
import com.example.data.model.VaultItemPayload
import com.example.data.storage.contract.EncryptionService
import com.example.data.storage.contract.StorageRepository
import com.example.data.storage.impl.EncryptionServiceImpl
import com.example.data.storage.impl.MetadataServiceImpl
import com.example.data.storage.impl.StorageRepositoryImpl
import com.example.data.storage.impl.StorageServiceImpl
import com.example.data.storage.impl.IntegrityServiceImpl
import com.example.data.storage.impl.TrashServiceImpl
import com.example.data.vault.email.model.EmailContentPayload
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

data class PasswordSensitiveFields(
    val username: String = "",
    val email: String = "",
    val websiteUrl: String = "",
    val recoveryEmail: String = "",
    val notes: String = ""
)

data class EmailSensitiveFields(
    val emailAddress: String = "",
    val recoveryEmail: String = ""
)

object SensitiveMetadataCrypto {

    private const val FIELD_VERSION = 1

    suspend fun encryptPasswordFields(
        encryptionService: EncryptionService,
        fields: PasswordSensitiveFields
    ): Result<String> {
        if (fields.username.isBlank() &&
            fields.email.isBlank() &&
            fields.websiteUrl.isBlank() &&
            fields.recoveryEmail.isBlank() &&
            fields.notes.isBlank()
        ) {
            return Result.success("")
        }
        val json = JSONObject().apply {
            put("v", FIELD_VERSION)
            put("username", fields.username)
            put("email", fields.email)
            put("websiteUrl", fields.websiteUrl)
            put("recoveryEmail", fields.recoveryEmail)
            put("notes", fields.notes)
        }.toString()
        val plainBytes = json.toByteArray(Charsets.UTF_8)
        return try {
            encryptionService.encrypt(plainBytes).map { cipher ->
                Base64.encodeToString(cipher, Base64.NO_WRAP)
            }
        } finally {
            plainBytes.fill(0)
        }
    }

    suspend fun decryptPasswordFields(
        encryptionService: EncryptionService,
        encryptedBase64: String
    ): Result<PasswordSensitiveFields> {
        if (encryptedBase64.isBlank()) return Result.success(PasswordSensitiveFields())
        val cipherBytes = try {
            Base64.decode(encryptedBase64, Base64.DEFAULT)
        } catch (e: Exception) {
            return Result.failure(e)
        }
        val decryptedResult = encryptionService.decrypt(cipherBytes)
        if (decryptedResult.isFailure) {
            return Result.failure(decryptedResult.exceptionOrNull() ?: IllegalStateException("Decrypt failed"))
        }
        val plainBytes = decryptedResult.getOrThrow()
        return try {
            val obj = JSONObject(String(plainBytes, Charsets.UTF_8))
            Result.success(
                PasswordSensitiveFields(
                    username = obj.optString("username", ""),
                    email = obj.optString("email", ""),
                    websiteUrl = obj.optString("websiteUrl", ""),
                    recoveryEmail = obj.optString("recoveryEmail", ""),
                    notes = obj.optString("notes", "")
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            plainBytes.fill(0)
        }
    }

    suspend fun encryptEmailFields(
        encryptionService: EncryptionService,
        fields: EmailSensitiveFields
    ): Result<String> {
        if (fields.emailAddress.isBlank() && fields.recoveryEmail.isBlank()) {
            return Result.success("")
        }
        val json = JSONObject().apply {
            put("v", FIELD_VERSION)
            put("emailAddress", fields.emailAddress)
            put("recoveryEmail", fields.recoveryEmail)
        }.toString()
        val plainBytes = json.toByteArray(Charsets.UTF_8)
        return try {
            encryptionService.encrypt(plainBytes).map { cipher ->
                Base64.encodeToString(cipher, Base64.NO_WRAP)
            }
        } finally {
            plainBytes.fill(0)
        }
    }

    suspend fun decryptEmailFields(
        encryptionService: EncryptionService,
        encryptedBase64: String
    ): Result<EmailSensitiveFields> {
        if (encryptedBase64.isBlank()) return Result.success(EmailSensitiveFields())
        val cipherBytes = try {
            Base64.decode(encryptedBase64, Base64.DEFAULT)
        } catch (e: Exception) {
            return Result.failure(e)
        }
        val decryptedResult = encryptionService.decrypt(cipherBytes)
        if (decryptedResult.isFailure) {
            return Result.failure(decryptedResult.exceptionOrNull() ?: IllegalStateException("Decrypt failed"))
        }
        val plainBytes = decryptedResult.getOrThrow()
        return try {
            val obj = JSONObject(String(plainBytes, Charsets.UTF_8))
            Result.success(
                EmailSensitiveFields(
                    emailAddress = obj.optString("emailAddress", ""),
                    recoveryEmail = obj.optString("recoveryEmail", "")
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            plainBytes.fill(0)
        }
    }

    suspend fun preparePasswordPayloadForStorage(
        payload: VaultItemPayload.Password,
        encryptionService: EncryptionService
    ): Result<VaultItemPayload.Password> {
        val hasPlaintextInputs = payload.username.isNotBlank() ||
            payload.email.isNotBlank() ||
            payload.websiteUrl.isNotBlank() ||
            payload.recoveryEmail.isNotBlank() ||
            payload.metadata.notes.isNotBlank()

        if (payload.encryptedSensitiveFields.isNotBlank() && !hasPlaintextInputs) {
            return Result.success(payload)
        }

        val existingDecrypted = if (payload.encryptedSensitiveFields.isNotBlank()) {
            decryptPasswordFields(encryptionService, payload.encryptedSensitiveFields).getOrNull()
        } else {
            null
        }

        val merged = PasswordSensitiveFields(
            username = payload.username.ifBlank { existingDecrypted?.username.orEmpty() },
            email = payload.email.ifBlank { existingDecrypted?.email.orEmpty() },
            websiteUrl = payload.websiteUrl.ifBlank { existingDecrypted?.websiteUrl.orEmpty() },
            recoveryEmail = payload.recoveryEmail.ifBlank { existingDecrypted?.recoveryEmail.orEmpty() },
            notes = payload.metadata.notes.ifBlank { existingDecrypted?.notes.orEmpty() }
        )

        return encryptPasswordFields(encryptionService, merged).map { cipherB64 ->
            payload.copy(
                metadata = payload.metadata.copy(notes = ""),
                websiteUrl = merged.websiteUrl,
                username = merged.username,
                email = merged.email,
                recoveryEmail = merged.recoveryEmail,
                encryptedSensitiveFields = cipherB64
            )
        }
    }

    suspend fun prepareEmailPayloadForStorage(
        payload: VaultItemPayload.Email,
        encryptionService: EncryptionService
    ): Result<VaultItemPayload.Email> {
        val hasPlaintextInputs = payload.emailAddress.isNotBlank() || payload.recoveryEmail.isNotBlank()
        if (payload.encryptedSensitiveFields.isNotBlank() && !hasPlaintextInputs) {
            return Result.success(payload)
        }

        val existingDecrypted = if (payload.encryptedSensitiveFields.isNotBlank()) {
            decryptEmailFields(encryptionService, payload.encryptedSensitiveFields).getOrNull()
        } else {
            null
        }

        val merged = EmailSensitiveFields(
            emailAddress = payload.emailAddress.ifBlank { existingDecrypted?.emailAddress.orEmpty() },
            recoveryEmail = payload.recoveryEmail.ifBlank { existingDecrypted?.recoveryEmail.orEmpty() }
        )

        return encryptEmailFields(encryptionService, merged).map { cipherB64 ->
            payload.copy(
                emailAddress = merged.emailAddress,
                recoveryEmail = merged.recoveryEmail,
                encryptedSensitiveFields = cipherB64
            )
        }
    }

    suspend fun hydratePasswordPayload(
        payload: VaultItemPayload.Password,
        encryptionService: EncryptionService
    ): VaultItemPayload.Password {
        if (payload.encryptedSensitiveFields.isBlank()) {
            return payload
        }
        val fields = decryptPasswordFields(encryptionService, payload.encryptedSensitiveFields)
            .getOrNull() ?: return payload
        return payload.copy(
            metadata = payload.metadata.copy(
                notes = payload.metadata.notes.ifBlank { fields.notes }
            ),
            username = payload.username.ifBlank { fields.username },
            email = payload.email.ifBlank { fields.email },
            websiteUrl = payload.websiteUrl.ifBlank { fields.websiteUrl },
            recoveryEmail = payload.recoveryEmail.ifBlank { fields.recoveryEmail }
        )
    }

    suspend fun hydrateEmailPayload(
        payload: VaultItemPayload.Email,
        encryptionService: EncryptionService
    ): VaultItemPayload.Email {
        if (payload.encryptedSensitiveFields.isBlank()) {
            return payload
        }
        val fields = decryptEmailFields(encryptionService, payload.encryptedSensitiveFields)
            .getOrNull() ?: return payload
        return payload.copy(
            emailAddress = payload.emailAddress.ifBlank { fields.emailAddress },
            recoveryEmail = payload.recoveryEmail.ifBlank { fields.recoveryEmail }
        )
    }
}

object VaultSensitiveDataMigrator {

    private val migrationMutex = Mutex()

    suspend fun migrateOnUnlock(context: Context) {
        val appContext = context.applicationContext
        runCatching {
            val db = VaultDatabase.getInstance(appContext)
            val vaultDao = db.vaultDao()
            val encryptionService = EncryptionServiceImpl()
            val storageService = StorageServiceImpl(appContext)
            val metadataService = MetadataServiceImpl(vaultDao, encryptionService)
            val integrityService = IntegrityServiceImpl(storageService, metadataService, encryptionService)
            val trashService = TrashServiceImpl(vaultDao, metadataService, storageService)
            val storageRepository = StorageRepositoryImpl(
                metadataService = metadataService,
                storageService = storageService,
                encryptionService = encryptionService,
                integrityService = integrityService,
                trashService = trashService
            )
            migrateLegacyPlaintextRowsIfNeeded(
                vaultDao = vaultDao,
                encryptionService = encryptionService,
                storageRepository = storageRepository
            )
        }
    }

    suspend fun migrateLegacyPlaintextRowsIfNeeded(
        vaultDao: VaultDao,
        encryptionService: EncryptionService,
        storageRepository: StorageRepository? = null
    ): Int = migrationMutex.withLock {
        var migratedCount = 0
        val entities = runCatching { vaultDao.getAllItemsSync() }.getOrElse { return@withLock 0 }

        for (entity in entities) {
            val isPassword = entity.payloadType == "PASSWORD" || entity.category == VaultCategoryType.PASSWORDS.name
            val isEmail = entity.payloadType == "EMAIL" || entity.category == VaultCategoryType.EMAILS.name
            if (!isPassword && !isEmail) continue

            val json = VaultLegacyClassifier.parseJsonSafely(entity.payloadMetadataJson)

            if (isPassword) {
                val hasPlaintextKeys = json.has("username") ||
                    json.has("email") ||
                    json.has("websiteUrl") ||
                    json.has("recoveryEmail") ||
                    entity.notes.isNotBlank()
                if (!hasPlaintextKeys) continue

                val domain = VaultEntityMapper.toPayloadDomain(entity) as? VaultItemPayload.Password ?: continue
                val existingCipher = json.optString("encryptedFields", "")
                val existingFields = if (existingCipher.isNotBlank()) {
                    SensitiveMetadataCrypto.decryptPasswordFields(encryptionService, existingCipher).getOrNull()
                } else {
                    null
                }
                val mergedFields = PasswordSensitiveFields(
                    username = json.optString("username", "").ifBlank { existingFields?.username.orEmpty() },
                    email = json.optString("email", "").ifBlank { existingFields?.email.orEmpty() },
                    websiteUrl = json.optString("websiteUrl", "").ifBlank { existingFields?.websiteUrl.orEmpty() },
                    recoveryEmail = json.optString("recoveryEmail", "").ifBlank { existingFields?.recoveryEmail.orEmpty() },
                    notes = entity.notes.ifBlank { existingFields?.notes.orEmpty() }
                )
                val encryptedB64 = SensitiveMetadataCrypto.encryptPasswordFields(encryptionService, mergedFields)
                    .getOrNull() ?: continue
                val cleanedDomain = domain.copy(
                    metadata = domain.metadata.copy(notes = ""),
                    encryptedSensitiveFields = encryptedB64
                )
                vaultDao.insertOrUpdateItem(VaultEntityMapper.toEntity(cleanedDomain.metadata, cleanedDomain))
                migratedCount++
            } else if (isEmail) {
                val hasPlaintextKeys = json.has("emailAddress") || json.has("recoveryEmail")
                val domain = VaultEntityMapper.toPayloadDomain(entity) as? VaultItemPayload.Email ?: continue
                val existingCipher = json.optString("encryptedFields", "")

                var emailAddress = json.optString("emailAddress", "")
                var recoveryEmail = json.optString("recoveryEmail", "")

                val existingEncContent: EmailContentPayload? = storageRepository?.getItemRawBytes(entity.id)
                    ?.getOrNull()
                    ?.let { raw ->
                        try {
                            EmailContentPayload.fromJsonString(String(raw, Charsets.UTF_8))
                        } catch (_: Exception) {
                            null
                        } finally {
                            raw.fill(0)
                        }
                    }

                if (existingEncContent != null) {
                    if (emailAddress.isBlank()) emailAddress = existingEncContent.emailAddress
                    if (recoveryEmail.isBlank()) recoveryEmail = existingEncContent.recoveryEmail
                }

                if (!hasPlaintextKeys && (existingCipher.isNotBlank() || existingEncContent != null)) {
                    continue
                }

                val existingFields = if (existingCipher.isNotBlank()) {
                    SensitiveMetadataCrypto.decryptEmailFields(encryptionService, existingCipher).getOrNull()
                } else {
                    null
                }
                val mergedEmail = EmailSensitiveFields(
                    emailAddress = emailAddress.ifBlank { existingFields?.emailAddress.orEmpty() },
                    recoveryEmail = recoveryEmail.ifBlank { existingFields?.recoveryEmail.orEmpty() }
                )
                val encryptedB64 = SensitiveMetadataCrypto.encryptEmailFields(encryptionService, mergedEmail)
                    .getOrNull() ?: continue

                if (storageRepository != null && existingEncContent == null &&
                    (mergedEmail.emailAddress.isNotBlank() || mergedEmail.recoveryEmail.isNotBlank())
                ) {
                    val contentPayload = EmailContentPayload(
                        emailAddress = mergedEmail.emailAddress,
                        displayName = domain.metadata.displayName.ifBlank { domain.metadata.title },
                        provider = domain.provider,
                        recoveryEmail = mergedEmail.recoveryEmail
                    )
                    val rawBytes = contentPayload.toJsonString().toByteArray(Charsets.UTF_8)
                    val cleanedPayload = domain.copy(
                        emailAddress = mergedEmail.emailAddress,
                        recoveryEmail = mergedEmail.recoveryEmail,
                        encryptedSensitiveFields = encryptedB64
                    )
                    storageRepository.saveItem(cleanedPayload, rawBytes)
                    rawBytes.fill(0)
                } else {
                    val cleanedPayload = domain.copy(
                        emailAddress = mergedEmail.emailAddress,
                        recoveryEmail = mergedEmail.recoveryEmail,
                        encryptedSensitiveFields = encryptedB64
                    )
                    vaultDao.insertOrUpdateItem(VaultEntityMapper.toEntity(cleanedPayload.metadata, cleanedPayload))
                }
                migratedCount++
            }
        }
        migratedCount
    }
}
