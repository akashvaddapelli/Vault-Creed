package com.example.data.webvault

import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class WebVaultFormatException(message: String, cause: Throwable? = null) :
    GeneralSecurityException(message, cause)

data class WebVaultKdfParams(
    val alg: String = WebVaultFormat.KDF_ALG_PBKDF2_SHA256,
    val iter: Int,
    val saltB64: String,
    val unknownFieldsJson: String = "{}"
)

data class WebVaultWrapParams(
    val ivB64: String,
    val ctB64: String,
    val unknownFieldsJson: String = "{}"
)

data class WebVaultMeta(
    val v: Int = 1,
    val kdf: WebVaultKdfParams,
    val wrap: WebVaultWrapParams,
    val rkdf: WebVaultKdfParams? = null,
    val rwrap: WebVaultWrapParams? = null,
    val created: String = "",
    val unknownFieldsJson: String = "{}"
)

data class WebVaultIndexEntry(
    val id: String,
    val name: String,
    val type: String,
    val size: Long,
    val added: String,
    val keyB64: String,
    val unknownFieldsJson: String = "{}"
) {
    fun decodeFileKey(): ByteArray {
        val key = WebVaultBase64.decode(keyB64)
        if (key.size != WebVaultFormat.KEY_SIZE_BYTES) {
            key.fill(0)
            throw WebVaultFormatException("Invalid file key length: ${key.size}")
        }
        return key
    }

    fun deletedAtIso(): String? {
        val obj = try {
            if (unknownFieldsJson.isBlank() || unknownFieldsJson == "{}") return null
            JSONObject(unknownFieldsJson)
        } catch (_: Exception) {
            return null
        }
        return obj.optString("deleted", "").takeIf { it.isNotBlank() }
    }

    fun withDeleted(deletedIso: String?): WebVaultIndexEntry {
        val obj = try {
            if (unknownFieldsJson.isBlank() || unknownFieldsJson == "{}") JSONObject() else JSONObject(unknownFieldsJson)
        } catch (_: Exception) {
            JSONObject()
        }
        if (deletedIso.isNullOrBlank()) {
            obj.remove("deleted")
        } else {
            obj.put("deleted", deletedIso)
        }
        val nextJson = if (obj.length() == 0) "{}" else obj.toString()
        return copy(unknownFieldsJson = nextJson)
    }
}

data class WebVaultIndex(
    val v: Int = 1,
    val files: List<WebVaultIndexEntry> = emptyList(),
    val unknownFieldsJson: String = "{}"
)

data class EncryptedFileStats(
    val plaintextBytes: Long,
    val encryptedBytes: Long,
    val chunkCount: Long,
    val chunkSize: Int
)

/**
 * Pure Kotlin RFC 4648 standard Base64 encoder/decoder with '=' padding.
 * Works uniformly across Android API 24+ and JVM unit tests.
 */
object WebVaultBase64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private val DECODE_TABLE = IntArray(256) { -1 }.apply {
        for (i in ALPHABET.indices) {
            this[ALPHABET[i].code] = i
        }
    }

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val hasB1 = i + 1 < data.size
            val hasB2 = i + 2 < data.size
            val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(ALPHABET[(triple ushr 18) and 0x3F])
            out.append(ALPHABET[(triple ushr 12) and 0x3F])
            out.append(if (hasB1) ALPHABET[(triple ushr 6) and 0x3F] else '=')
            out.append(if (hasB2) ALPHABET[triple and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    fun decode(input: String): ByteArray {
        val cleaned = buildString(input.length) {
            for (ch in input) {
                if (!ch.isWhitespace()) append(ch)
            }
        }
        if (cleaned.isEmpty()) return ByteArray(0)
        if (cleaned.length % 4 != 0) {
            throw IllegalArgumentException("Invalid Base64 length: ${cleaned.length}")
        }

        val padCount = when {
            cleaned.endsWith("==") -> 2
            cleaned.endsWith("=") -> 1
            else -> 0
        }
        val outLen = (cleaned.length / 4) * 3 - padCount
        val out = ByteArray(outLen)

        var inIdx = 0
        var outIdx = 0
        while (inIdx < cleaned.length) {
            val isLastQuad = inIdx + 4 == cleaned.length
            val c0 = cleaned[inIdx]
            val c1 = cleaned[inIdx + 1]
            val c2 = cleaned[inIdx + 2]
            val c3 = cleaned[inIdx + 3]

            val v0 = decodeChar(c0)
            val v1 = decodeChar(c1)

            val v2 = if (isLastQuad && c2 == '=' && c3 == '=') {
                0
            } else {
                decodeChar(c2)
            }
            val v3 = if (isLastQuad && c3 == '=') {
                0
            } else {
                decodeChar(c3)
            }

            if ((c2 == '=' || c3 == '=') && !isLastQuad) {
                throw IllegalArgumentException("Unexpected Base64 padding before end")
            }

            val triple = (v0 shl 18) or (v1 shl 12) or (v2 shl 6) or v3
            out[outIdx++] = ((triple ushr 16) and 0xFF).toByte()
            if (outIdx < outLen) {
                out[outIdx++] = ((triple ushr 8) and 0xFF).toByte()
            }
            if (outIdx < outLen) {
                out[outIdx++] = (triple and 0xFF).toByte()
            }
            inIdx += 4
        }
        return out
    }

    private fun decodeChar(ch: Char): Int {
        val code = ch.code
        val value = if (code in 0..255) DECODE_TABLE[code] else -1
        if (value < 0) {
            throw IllegalArgumentException("Invalid Base64 character: '$ch'")
        }
        return value
    }
}

/**
 * Byte-for-byte implementation of the Android Helper Web Vault v1 format (`docs/FORMAT.md`).
 * - `meta.json`: PBKDF2-SHA256 + AES-256-GCM master key wrap & recovery wrap (AAD "AH-meta-v1")
 * - `index.bin`: "AHI1" + 12B IV + AES-256-GCM UTF-8 JSON (AAD "AH-index-v1")
 * - Encrypted files: "AHF1" + uint32BE chunkSize + 8B noncePrefix + streaming GCM chunks
 */
object WebVaultFormat {
    const val META_VERSION = 1
    const val INDEX_VERSION = 1
    const val KDF_ALG_PBKDF2_SHA256 = "PBKDF2-SHA256"
    const val KEY_SIZE_BYTES = 32
    const val SALT_SIZE_BYTES = 16
    const val GCM_IV_SIZE_BYTES = 12
    const val GCM_TAG_SIZE_BYTES = 16
    const val GCM_TAG_SIZE_BITS = 128
    const val NONCE_PREFIX_SIZE_BYTES = 8
    const val FILE_HEADER_SIZE_BYTES = 16
    const val DEFAULT_CHUNK_SIZE_BYTES = 1_048_576 // 1 MiB
    const val MAX_CHUNK_SIZE_BYTES = 16 * 1024 * 1024
    const val DEFAULT_PASSPHRASE_ITERATIONS = 600_000
    const val DEFAULT_RECOVERY_ITERATIONS = 200_000

    private val META_AAD = "AH-meta-v1".toByteArray(Charsets.UTF_8)
    private val INDEX_AAD = "AH-index-v1".toByteArray(Charsets.UTF_8)
    private val INDEX_MAGIC = byteArrayOf('A'.code.toByte(), 'H'.code.toByte(), 'I'.code.toByte(), '1'.code.toByte())
    private val FILE_MAGIC = byteArrayOf('A'.code.toByte(), 'H'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte())

    private val secureRandom = SecureRandom()

    fun generateRandomKey(): ByteArray = ByteArray(KEY_SIZE_BYTES).also { secureRandom.nextBytes(it) }

    fun normalizeRecoveryCode(recoveryCode: String): String {
        val sb = StringBuilder(recoveryCode.length)
        for (raw in recoveryCode) {
            if (raw == '-' || raw.isWhitespace()) continue
            val upper = raw.uppercaseChar()
            val mapped = when (upper) {
                'O' -> '0'
                'I', 'L' -> '1'
                else -> upper
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    fun deriveKeyPbkdf2Sha256(
        secret: String,
        salt: ByteArray,
        iterations: Int
    ): ByteArray {
        val chars = secret.toCharArray()
        return try {
            deriveKeyPbkdf2Sha256(chars, salt, iterations)
        } finally {
            chars.fill('\u0000')
        }
    }

    fun deriveKeyPbkdf2Sha256(
        secretChars: CharArray,
        salt: ByteArray,
        iterations: Int
    ): ByteArray {
        if (iterations <= 0) {
            throw WebVaultFormatException("Invalid PBKDF2 iteration count: $iterations")
        }
        if (salt.isEmpty()) {
            throw WebVaultFormatException("PBKDF2 salt must not be empty")
        }
        val spec = PBEKeySpec(secretChars, salt, iterations, KEY_SIZE_BYTES * 8)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val encoded = factory.generateSecret(spec).encoded
            if (encoded.size != KEY_SIZE_BYTES) {
                encoded.fill(0)
                throw WebVaultFormatException("Unexpected derived key length: ${encoded.size}")
            }
            encoded
        } finally {
            spec.clearPassword()
        }
    }

    // -------------------------------------------------------------------------
    // meta.json
    // -------------------------------------------------------------------------

    fun parseMeta(metaJson: String): WebVaultMeta {
        val root = try {
            JSONObject(metaJson)
        } catch (e: Exception) {
            throw WebVaultFormatException("Invalid meta.json format", e)
        }
        val version = root.optInt("v", -1)
        if (version != META_VERSION) {
            throw WebVaultFormatException("Unsupported meta version: $version")
        }

        val kdfObj = root.optJSONObject("kdf")
            ?: throw WebVaultFormatException("Missing 'kdf' object in meta.json")
        val wrapObj = root.optJSONObject("wrap")
            ?: throw WebVaultFormatException("Missing 'wrap' object in meta.json")

        val rkdfObj = root.optJSONObject("rkdf")
        val rwrapObj = root.optJSONObject("rwrap")

        return WebVaultMeta(
            v = version,
            kdf = parseKdf(kdfObj),
            wrap = parseWrap(wrapObj),
            rkdf = rkdfObj?.let { parseKdf(it) },
            rwrap = rwrapObj?.let { parseWrap(it) },
            created = root.optString("created", ""),
            unknownFieldsJson = extractUnknownFieldsJson(
                root,
                setOf("v", "kdf", "wrap", "rkdf", "rwrap", "created")
            )
        )
    }

    fun encodeMeta(meta: WebVaultMeta): String {
        val root = parseJsonOrEmpty(meta.unknownFieldsJson)
        root.put("v", meta.v)
        root.put("kdf", encodeKdf(meta.kdf))
        root.put("wrap", encodeWrap(meta.wrap))
        if (meta.rkdf != null) {
            root.put("rkdf", encodeKdf(meta.rkdf))
        }
        if (meta.rwrap != null) {
            root.put("rwrap", encodeWrap(meta.rwrap))
        }
        if (meta.created.isNotEmpty() || root.has("created")) {
            root.put("created", meta.created)
        }
        return root.toString()
    }

    fun createMeta(
        passphrase: String,
        recoveryCode: String,
        passphraseIterations: Int = DEFAULT_PASSPHRASE_ITERATIONS,
        recoveryIterations: Int = DEFAULT_RECOVERY_ITERATIONS,
        createdIso: String = currentIsoUtcTimestamp(),
        masterKey: ByteArray = generateRandomKey()
    ): Pair<WebVaultMeta, ByteArray> {
        if (masterKey.size != KEY_SIZE_BYTES) {
            throw WebVaultFormatException("Master key must be $KEY_SIZE_BYTES bytes")
        }
        val kdfSalt = ByteArray(SALT_SIZE_BYTES).also { secureRandom.nextBytes(it) }
        val wrapIv = ByteArray(GCM_IV_SIZE_BYTES).also { secureRandom.nextBytes(it) }
        val rkdfSalt = ByteArray(SALT_SIZE_BYTES).also { secureRandom.nextBytes(it) }
        val rwrapIv = ByteArray(GCM_IV_SIZE_BYTES).also { secureRandom.nextBytes(it) }

        val normalizedRecovery = normalizeRecoveryCode(recoveryCode)
        val passWrappingKey = deriveKeyPbkdf2Sha256(passphrase, kdfSalt, passphraseIterations)
        val recWrappingKey = deriveKeyPbkdf2Sha256(normalizedRecovery, rkdfSalt, recoveryIterations)
        return try {
            val wrapCt = aesGcmEncrypt(passWrappingKey, wrapIv, masterKey, META_AAD)
            val rwrapCt = aesGcmEncrypt(recWrappingKey, rwrapIv, masterKey, META_AAD)
            val meta = WebVaultMeta(
                v = META_VERSION,
                kdf = WebVaultKdfParams(
                    alg = KDF_ALG_PBKDF2_SHA256,
                    iter = passphraseIterations,
                    saltB64 = WebVaultBase64.encode(kdfSalt)
                ),
                wrap = WebVaultWrapParams(
                    ivB64 = WebVaultBase64.encode(wrapIv),
                    ctB64 = WebVaultBase64.encode(wrapCt)
                ),
                rkdf = WebVaultKdfParams(
                    alg = KDF_ALG_PBKDF2_SHA256,
                    iter = recoveryIterations,
                    saltB64 = WebVaultBase64.encode(rkdfSalt)
                ),
                rwrap = WebVaultWrapParams(
                    ivB64 = WebVaultBase64.encode(rwrapIv),
                    ctB64 = WebVaultBase64.encode(rwrapCt)
                ),
                created = createdIso
            )
            meta to masterKey
        } finally {
            passWrappingKey.fill(0)
            recWrappingKey.fill(0)
            kdfSalt.fill(0)
            rkdfSalt.fill(0)
        }
    }

    fun unwrapMasterKeyWithPassphrase(metaJson: String, passphrase: String): ByteArray {
        return unwrapMasterKeyWithPassphrase(parseMeta(metaJson), passphrase)
    }

    fun unwrapMasterKeyWithPassphrase(meta: WebVaultMeta, passphrase: String): ByteArray {
        val chars = passphrase.toCharArray()
        return try {
            unwrapMasterKeyWithPassphrase(meta, chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    fun unwrapMasterKeyWithPassphrase(metaJson: String, passphraseChars: CharArray): ByteArray {
        return unwrapMasterKeyWithPassphrase(parseMeta(metaJson), passphraseChars)
    }

    fun unwrapMasterKeyWithPassphrase(meta: WebVaultMeta, passphraseChars: CharArray): ByteArray {
        return unwrapMasterKey(
            kdf = meta.kdf,
            wrap = meta.wrap,
            secretChars = passphraseChars
        )
    }

    fun unwrapMasterKeyWithRecoveryCode(metaJson: String, recoveryCode: String): ByteArray {
        return unwrapMasterKeyWithRecoveryCode(parseMeta(metaJson), recoveryCode)
    }

    fun unwrapMasterKeyWithRecoveryCode(meta: WebVaultMeta, recoveryCode: String): ByteArray {
        val rkdf = meta.rkdf ?: throw WebVaultFormatException("Missing 'rkdf' in meta.json")
        val rwrap = meta.rwrap ?: throw WebVaultFormatException("Missing 'rwrap' in meta.json")
        val normalized = normalizeRecoveryCode(recoveryCode)
        val chars = normalized.toCharArray()
        return try {
            unwrapMasterKey(
                kdf = rkdf,
                wrap = rwrap,
                secretChars = chars
            )
        } finally {
            chars.fill('\u0000')
        }
    }

    private fun unwrapMasterKey(
        kdf: WebVaultKdfParams,
        wrap: WebVaultWrapParams,
        secretChars: CharArray
    ): ByteArray {
        if (kdf.alg != KDF_ALG_PBKDF2_SHA256) {
            throw WebVaultFormatException("Unsupported KDF algorithm: ${kdf.alg}")
        }
        val salt = try {
            WebVaultBase64.decode(kdf.saltB64)
        } catch (e: Exception) {
            throw WebVaultFormatException("Invalid KDF salt Base64", e)
        }
        val iv = try {
            WebVaultBase64.decode(wrap.ivB64)
        } catch (e: Exception) {
            throw WebVaultFormatException("Invalid wrap IV Base64", e)
        }
        val ct = try {
            WebVaultBase64.decode(wrap.ctB64)
        } catch (e: Exception) {
            throw WebVaultFormatException("Invalid wrap ciphertext Base64", e)
        }
        if (iv.size != GCM_IV_SIZE_BYTES) {
            throw WebVaultFormatException("Invalid wrap IV length: ${iv.size}")
        }
        if (ct.size < GCM_TAG_SIZE_BYTES) {
            throw WebVaultFormatException("Invalid wrap ciphertext length: ${ct.size}")
        }

        val wrappingKey = deriveKeyPbkdf2Sha256(secretChars, salt, kdf.iter)
        return try {
            val masterKey = aesGcmDecrypt(wrappingKey, iv, ct, META_AAD)
            if (masterKey.size != KEY_SIZE_BYTES) {
                masterKey.fill(0)
                throw WebVaultFormatException("Unwrapped master key has invalid length: ${masterKey.size}")
            }
            masterKey
        } finally {
            wrappingKey.fill(0)
            salt.fill(0)
        }
    }

    // -------------------------------------------------------------------------
    // index.bin
    // -------------------------------------------------------------------------

    fun decodeIndexJson(jsonStr: String): WebVaultIndex {
        val root = try {
            JSONObject(jsonStr)
        } catch (e: Exception) {
            throw WebVaultFormatException("Invalid index JSON", e)
        }
        val version = root.optInt("v", -1)
        if (version != INDEX_VERSION) {
            throw WebVaultFormatException("Unsupported index version: $version")
        }

        val filesArr = root.optJSONArray("files") ?: JSONArray()
        val entries = ArrayList<WebVaultIndexEntry>(filesArr.length())
        val knownEntryKeys = setOf("id", "name", "type", "size", "added", "k")

        for (i in 0 until filesArr.length()) {
            val obj = filesArr.optJSONObject(i)
                ?: throw WebVaultFormatException("Invalid file entry at index $i")
            if (!obj.has("id") || !obj.has("name") || !obj.has("k")) {
                throw WebVaultFormatException("Missing required file fields at index $i")
            }
            entries.add(
                WebVaultIndexEntry(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    type = obj.optString("type", "application/octet-stream"),
                    size = obj.optLong("size", 0L),
                    added = obj.optString("added", ""),
                    keyB64 = obj.getString("k"),
                    unknownFieldsJson = extractUnknownFieldsJson(obj, knownEntryKeys)
                )
            )
        }

        return WebVaultIndex(
            v = version,
            files = entries,
            unknownFieldsJson = extractUnknownFieldsJson(root, setOf("v", "files"))
        )
    }

    fun encodeIndexJson(index: WebVaultIndex): String {
        val root = parseJsonOrEmpty(index.unknownFieldsJson)
        root.put("v", index.v)
        val filesArr = JSONArray()
        for (entry in index.files) {
            val obj = parseJsonOrEmpty(entry.unknownFieldsJson)
            obj.put("id", entry.id)
            obj.put("name", entry.name)
            obj.put("type", entry.type)
            obj.put("size", entry.size)
            obj.put("added", entry.added)
            obj.put("k", entry.keyB64)
            filesArr.put(obj)
        }
        root.put("files", filesArr)
        return root.toString()
    }

    fun decodeIndex(indexBin: ByteArray, masterKey: ByteArray): WebVaultIndex {
        if (masterKey.size != KEY_SIZE_BYTES) {
            throw WebVaultFormatException("Master key must be $KEY_SIZE_BYTES bytes")
        }
        val minLen = INDEX_MAGIC.size + GCM_IV_SIZE_BYTES + GCM_TAG_SIZE_BYTES
        if (indexBin.size < minLen) {
            throw WebVaultFormatException("index.bin too short: ${indexBin.size} bytes")
        }
        for (i in INDEX_MAGIC.indices) {
            if (indexBin[i] != INDEX_MAGIC[i]) {
                throw WebVaultFormatException("Invalid index.bin magic header")
            }
        }
        val ivStart = INDEX_MAGIC.size
        val ivEnd = ivStart + GCM_IV_SIZE_BYTES
        val iv = indexBin.copyOfRange(ivStart, ivEnd)
        val ct = indexBin.copyOfRange(ivEnd, indexBin.size)
        val plainBytes = aesGcmDecrypt(masterKey, iv, ct, INDEX_AAD)
        return try {
            val jsonStr = String(plainBytes, Charsets.UTF_8)
            decodeIndexJson(jsonStr)
        } finally {
            plainBytes.fill(0)
        }
    }

    fun encodeIndex(index: WebVaultIndex, masterKey: ByteArray): ByteArray {
        if (masterKey.size != KEY_SIZE_BYTES) {
            throw WebVaultFormatException("Master key must be $KEY_SIZE_BYTES bytes")
        }
        val iv = ByteArray(GCM_IV_SIZE_BYTES).also { secureRandom.nextBytes(it) }
        val plainBytes = encodeIndexJson(index).toByteArray(Charsets.UTF_8)
        return try {
            val ct = aesGcmEncrypt(masterKey, iv, plainBytes, INDEX_AAD)
            val out = ByteArray(INDEX_MAGIC.size + GCM_IV_SIZE_BYTES + ct.size)
            System.arraycopy(INDEX_MAGIC, 0, out, 0, INDEX_MAGIC.size)
            System.arraycopy(iv, 0, out, INDEX_MAGIC.size, GCM_IV_SIZE_BYTES)
            System.arraycopy(ct, 0, out, INDEX_MAGIC.size + GCM_IV_SIZE_BYTES, ct.size)
            out
        } finally {
            plainBytes.fill(0)
        }
    }

    // -------------------------------------------------------------------------
    // Streaming Encrypted File Format ("AHF1")
    // -------------------------------------------------------------------------

    fun encryptFileStream(
        input: InputStream,
        output: OutputStream,
        fileKey: ByteArray,
        chunkSize: Int = DEFAULT_CHUNK_SIZE_BYTES,
        noncePrefix: ByteArray? = null
    ): EncryptedFileStats {
        if (fileKey.size != KEY_SIZE_BYTES) {
            throw WebVaultFormatException("File key must be $KEY_SIZE_BYTES bytes")
        }
        if (chunkSize <= 0 || chunkSize > MAX_CHUNK_SIZE_BYTES) {
            throw WebVaultFormatException("Unsupported chunk size: $chunkSize")
        }
        val prefix = if (noncePrefix != null) {
            if (noncePrefix.size != NONCE_PREFIX_SIZE_BYTES) {
                throw WebVaultFormatException("Nonce prefix must be $NONCE_PREFIX_SIZE_BYTES bytes")
            }
            noncePrefix.copyOf()
        } else {
            ByteArray(NONCE_PREFIX_SIZE_BYTES).also { secureRandom.nextBytes(it) }
        }

        val header = ByteArray(FILE_HEADER_SIZE_BYTES)
        System.arraycopy(FILE_MAGIC, 0, header, 0, FILE_MAGIC.size)
        ByteBuffer.wrap(header, 4, 4).order(ByteOrder.BIG_ENDIAN).putInt(chunkSize)
        System.arraycopy(prefix, 0, header, 8, NONCE_PREFIX_SIZE_BYTES)

        val plainBuf = ByteArray(chunkSize)
        val cipherBuf = ByteArray(chunkSize + GCM_TAG_SIZE_BYTES)
        val nonce = ByteArray(GCM_IV_SIZE_BYTES)
        System.arraycopy(prefix, 0, nonce, 0, NONCE_PREFIX_SIZE_BYTES)
        val aad = ByteArray(FILE_HEADER_SIZE_BYTES + 1)
        System.arraycopy(header, 0, aad, 0, FILE_HEADER_SIZE_BYTES)
        val keyCopy = fileKey.copyOf()
        val keySpec = SecretKeySpec(keyCopy, "AES")

        try {
            output.write(header)

            var totalPlaintextBytes = 0L
            var totalEncryptedBytes = FILE_HEADER_SIZE_BYTES.toLong()
            var chunkIndex = 0L
            var hasPendingByte = false
            var pendingByte = 0

            while (true) {
                if (chunkIndex > 0xFFFFFFFFL) {
                    throw WebVaultFormatException("File exceeds maximum uint32 chunk count")
                }

                var filled = 0
                if (hasPendingByte) {
                    plainBuf[0] = pendingByte.toByte()
                    filled = 1
                    hasPendingByte = false
                }

                val extraRead = readUpTo(input, plainBuf, filled, chunkSize - filled)
                filled += extraRead

                val isLast: Boolean
                if (filled < chunkSize) {
                    // Hit EOF before filling chunk -> this is the last chunk (including 0-byte empty file chunk 0)
                    isLast = true
                } else {
                    // Exact full chunk -> 1-byte lookahead decides whether more chunks follow
                    val lookahead = input.read()
                    if (lookahead == -1) {
                        isLast = true
                    } else {
                        isLast = false
                        hasPendingByte = true
                        pendingByte = lookahead
                    }
                }

                writeUint32BigEndian(nonce, NONCE_PREFIX_SIZE_BYTES, chunkIndex)
                aad[FILE_HEADER_SIZE_BYTES] = if (isLast) 1.toByte() else 0.toByte()

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_SIZE_BITS, nonce))
                cipher.updateAAD(aad)
                val encryptedLen = cipher.doFinal(plainBuf, 0, filled, cipherBuf, 0)
                output.write(cipherBuf, 0, encryptedLen)

                totalPlaintextBytes += filled.toLong()
                totalEncryptedBytes += encryptedLen.toLong()
                chunkIndex++

                if (isLast) {
                    break
                }
            }
            output.flush()
            return EncryptedFileStats(
                plaintextBytes = totalPlaintextBytes,
                encryptedBytes = totalEncryptedBytes,
                chunkCount = chunkIndex,
                chunkSize = chunkSize
            )
        } finally {
            plainBuf.fill(0)
            cipherBuf.fill(0)
            nonce.fill(0)
            aad.fill(0)
            prefix.fill(0)
            keyCopy.fill(0)
        }
    }

    fun decryptFileStream(
        input: InputStream,
        output: OutputStream,
        fileKey: ByteArray
    ): Long {
        if (fileKey.size != KEY_SIZE_BYTES) {
            throw WebVaultFormatException("File key must be $KEY_SIZE_BYTES bytes")
        }

        val header = ByteArray(FILE_HEADER_SIZE_BYTES)
        val headerRead = readUpTo(input, header, 0, FILE_HEADER_SIZE_BYTES)
        if (headerRead < FILE_HEADER_SIZE_BYTES) {
            throw EOFException("Truncated AHF1 file header: $headerRead bytes")
        }
        for (i in FILE_MAGIC.indices) {
            if (header[i] != FILE_MAGIC[i]) {
                throw WebVaultFormatException("Invalid AHF1 file magic header")
            }
        }

        val chunkSizeLong = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
        if (chunkSizeLong <= 0L || chunkSizeLong > MAX_CHUNK_SIZE_BYTES.toLong()) {
            throw WebVaultFormatException("Unsupported AHF1 chunk size: $chunkSizeLong")
        }
        val chunkSize = chunkSizeLong.toInt()
        val maxEncryptedChunkSize = chunkSize + GCM_TAG_SIZE_BYTES

        val cipherBuf = ByteArray(maxEncryptedChunkSize)
        val plainBuf = ByteArray(maxEncryptedChunkSize)
        val nonce = ByteArray(GCM_IV_SIZE_BYTES)
        System.arraycopy(header, 8, nonce, 0, NONCE_PREFIX_SIZE_BYTES)
        val aad = ByteArray(FILE_HEADER_SIZE_BYTES + 1)
        System.arraycopy(header, 0, aad, 0, FILE_HEADER_SIZE_BYTES)
        val keyCopy = fileKey.copyOf()
        val keySpec = SecretKeySpec(keyCopy, "AES")

        try {
            var totalPlaintextBytes = 0L
            var chunkIndex = 0L
            var hasPendingByte = false
            var pendingByte = 0

            while (true) {
                if (chunkIndex > 0xFFFFFFFFL) {
                    throw WebVaultFormatException("File exceeds maximum uint32 chunk count")
                }

                var filled = 0
                if (hasPendingByte) {
                    cipherBuf[0] = pendingByte.toByte()
                    filled = 1
                    hasPendingByte = false
                }

                val extraRead = readUpTo(input, cipherBuf, filled, maxEncryptedChunkSize - filled)
                filled += extraRead

                if (filled == 0) {
                    if (chunkIndex == 0L) {
                        throw WebVaultFormatException("Missing initial encrypted chunk")
                    }
                    break
                }
                if (filled < GCM_TAG_SIZE_BYTES) {
                    throw WebVaultFormatException("Truncated encrypted chunk at index $chunkIndex ($filled bytes)")
                }

                val isLast: Boolean
                if (filled < maxEncryptedChunkSize) {
                    isLast = true
                } else {
                    val lookahead = input.read()
                    if (lookahead == -1) {
                        isLast = true
                    } else {
                        isLast = false
                        hasPendingByte = true
                        pendingByte = lookahead
                    }
                }

                writeUint32BigEndian(nonce, NONCE_PREFIX_SIZE_BYTES, chunkIndex)
                aad[FILE_HEADER_SIZE_BYTES] = if (isLast) 1.toByte() else 0.toByte()

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_SIZE_BITS, nonce))
                cipher.updateAAD(aad)
                val plainLen = cipher.doFinal(cipherBuf, 0, filled, plainBuf, 0)
                if (plainLen > 0) {
                    output.write(plainBuf, 0, plainLen)
                    totalPlaintextBytes += plainLen.toLong()
                }
                chunkIndex++

                if (isLast) {
                    break
                }
            }
            output.flush()
            return totalPlaintextBytes
        } finally {
            cipherBuf.fill(0)
            plainBuf.fill(0)
            nonce.fill(0)
            aad.fill(0)
            keyCopy.fill(0)
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private fun aesGcmEncrypt(
        keyBytes: ByteArray,
        iv: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        val keySpec = SecretKeySpec(keyBytes, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_SIZE_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    private fun aesGcmDecrypt(
        keyBytes: ByteArray,
        iv: ByteArray,
        ciphertextWithTag: ByteArray,
        aad: ByteArray
    ): ByteArray {
        val keySpec = SecretKeySpec(keyBytes, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(GCM_TAG_SIZE_BITS, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextWithTag)
    }

    private fun readUpTo(
        input: InputStream,
        buffer: ByteArray,
        offset: Int,
        length: Int
    ): Int {
        var total = 0
        while (total < length) {
            val read = input.read(buffer, offset + total, length - total)
            if (read == -1) break
            total += read
        }
        return total
    }

    private fun writeUint32BigEndian(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = ((value ushr 24) and 0xFFL).toByte()
        dst[offset + 1] = ((value ushr 16) and 0xFFL).toByte()
        dst[offset + 2] = ((value ushr 8) and 0xFFL).toByte()
        dst[offset + 3] = (value and 0xFFL).toByte()
    }

    private fun parseKdf(obj: JSONObject): WebVaultKdfParams {
        if (!obj.has("alg") || !obj.has("iter") || !obj.has("salt")) {
            throw WebVaultFormatException("Missing required KDF fields")
        }
        return WebVaultKdfParams(
            alg = obj.getString("alg"),
            iter = obj.getInt("iter"),
            saltB64 = obj.getString("salt"),
            unknownFieldsJson = extractUnknownFieldsJson(obj, setOf("alg", "iter", "salt"))
        )
    }

    private fun encodeKdf(kdf: WebVaultKdfParams): JSONObject {
        val obj = parseJsonOrEmpty(kdf.unknownFieldsJson)
        obj.put("alg", kdf.alg)
        obj.put("iter", kdf.iter)
        obj.put("salt", kdf.saltB64)
        return obj
    }

    private fun parseWrap(obj: JSONObject): WebVaultWrapParams {
        if (!obj.has("iv") || !obj.has("ct")) {
            throw WebVaultFormatException("Missing required wrap fields")
        }
        return WebVaultWrapParams(
            ivB64 = obj.getString("iv"),
            ctB64 = obj.getString("ct"),
            unknownFieldsJson = extractUnknownFieldsJson(obj, setOf("iv", "ct"))
        )
    }

    private fun encodeWrap(wrap: WebVaultWrapParams): JSONObject {
        val obj = parseJsonOrEmpty(wrap.unknownFieldsJson)
        obj.put("iv", wrap.ivB64)
        obj.put("ct", wrap.ctB64)
        return obj
    }

    private fun extractUnknownFieldsJson(obj: JSONObject, knownKeys: Set<String>): String {
        val extras = JSONObject()
        val iter = obj.keys()
        while (iter.hasNext()) {
            val key = iter.next()
            if (key !in knownKeys) {
                extras.put(key, obj.get(key))
            }
        }
        return if (extras.length() == 0) "{}" else extras.toString()
    }

    private fun parseJsonOrEmpty(raw: String): JSONObject {
        if (raw.isBlank() || raw == "{}") return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    fun formatIsoUtcEpochMs(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(epochMs))
    }

    fun parseIsoUtcEpochMs(iso: String): Long? {
        val trimmed = iso.trim()
        if (trimmed.isEmpty()) return null
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in patterns) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
                fmt.timeZone = TimeZone.getTimeZone("UTC")
                fmt.isLenient = false
                val parsed = fmt.parse(trimmed)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {}
        }
        return null
    }

    private fun currentIsoUtcTimestamp(): String {
        return formatIsoUtcEpochMs(System.currentTimeMillis())
    }
}

/**
 * Merges entries into a freshly loaded [WebVaultIndex] without dropping existing entries, matched by [WebVaultIndexEntry.id].
 */
object WebVaultIndexMerge {

    fun merge(
        existing: WebVaultIndex,
        entriesToAdd: List<WebVaultIndexEntry>,
        overwriteExisting: Boolean = true
    ): WebVaultIndex {
        if (entriesToAdd.isEmpty()) return existing

        val mergedById = LinkedHashMap<String, WebVaultIndexEntry>(
            existing.files.size + entriesToAdd.size
        )
        for (item in existing.files) {
            mergedById[item.id] = item
        }
        for (incoming in entriesToAdd) {
            if (overwriteExisting || !mergedById.containsKey(incoming.id)) {
                mergedById[incoming.id] = incoming
            }
        }
        return existing.copy(files = mergedById.values.toList())
    }

    fun mergeEntry(
        existing: WebVaultIndex,
        entry: WebVaultIndexEntry,
        overwriteExisting: Boolean = true
    ): WebVaultIndex = merge(existing, listOf(entry), overwriteExisting)

    fun mergeIntoEncryptedIndex(
        existingIndexBin: ByteArray?,
        masterKey: ByteArray,
        entriesToAdd: List<WebVaultIndexEntry>,
        overwriteExisting: Boolean = true
    ): ByteArray {
        val baseIndex = if (existingIndexBin == null || existingIndexBin.isEmpty()) {
            WebVaultIndex()
        } else {
            WebVaultFormat.decodeIndex(existingIndexBin, masterKey)
        }
        val merged = merge(baseIndex, entriesToAdd, overwriteExisting)
        return WebVaultFormat.encodeIndex(merged, masterKey)
    }
}
